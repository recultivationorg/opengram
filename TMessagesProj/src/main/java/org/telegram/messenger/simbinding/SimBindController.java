package org.telegram.messenger.simbinding;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.SystemClock;
import android.telephony.SubscriptionManager;

import androidx.core.content.ContextCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BaseController;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.OpengramClientFingerprint;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.tl.TL_account;

/**
 * SIM binding (India, DoT), diagnostics only: this client never binds, reports the SIM or freezes itself. It only
 * sends account.reportSimBindDiagnostics observations ({@link SimBindDiagnostics}) while the server enables them for
 * the account, at the triggers of the spec that apply without a binding: foreground, resume, background, SIM change,
 * login and logout.
 *
 * Threading: everything runs on the stage queue; {@link #getState()} may be read from any thread.
 */
public class SimBindController extends BaseController {

    private static final long SIM_DEBOUNCE_MS = 5_000;

    private static final SimBindController[] Instance = new SimBindController[UserConfig.MAX_ACCOUNT_COUNT];

    public static SimBindController getInstance(int num) {
        SimBindController local = Instance[num];
        if (local == null) {
            synchronized (SimBindController.class) {
                local = Instance[num];
                if (local == null) {
                    Instance[num] = local = new SimBindController(num);
                }
            }
        }
        return local;
    }

    private final SimBindDiagnostics diagnostics;
    /** The account's state as the server last pushed it; null until an updateSimBindState comes. */
    private volatile TL_account.simBindState state;
    private Runnable pendingSimDiag;
    /** elapsedRealtime when the app went to the background, 0 before the first time. */
    private static volatile long backgroundSince;

    private SimBindController(int num) {
        super(num);
        diagnostics = new SimBindDiagnostics(num);
    }

    public TL_account.simBindState getState() {
        return state;
    }

    // region inputs

    /** updateSimBindState came in: kept only for the diagnostics. */
    public void processUpdate(TL_account.updateSimBindState update) {
        if (update == null || update.state == null) {
            return;
        }
        Utilities.stageQueue.postRunnable(() -> {
            state = update.state;
        });
    }

    /** Timer tick of the account (stage queue): retries of the diagnostics upload. */
    public void onTimerTick() {
        if (!getUserConfig().isClientActivated()) {
            return;
        }
        if (diagnostics.isEnabled()) {
            ensureSimListener();
        }
        diagnostics.onTick();
    }

    /** A new authorization of this account (the controller was just cleaned up for it). */
    public void onLogin() {
        Utilities.stageQueue.postRunnable(() -> diagnostics.setPendingLogin(diagEvent(SimBindDiagnostics.TRIGGER_LOGIN)));
    }

    /** help.getAppConfig of this account was applied. */
    public void onAppConfig() {
        Utilities.stageQueue.postRunnable(diagnostics::onConfigChanged);
    }

    /**
     * Explicit logout: {@code sendLogOut} (auth.logOut) runs after one bounded diagnostics upload, or at once when
     * diagnostics are off. The local logout doesn't wait for it.
     */
    public void beforeLogout(Runnable sendLogOut) {
        final boolean enabled = diagnostics.isEnabled();
        Utilities.stageQueue.postRunnable(() -> diagnostics.beforeLogout(enabled, enabled ? diagEvent(SimBindDiagnostics.TRIGGER_LOGOUT) : null, sendLogOut));
    }

    public void cleanup() {
        Utilities.stageQueue.postRunnable(() -> {
            state = null;
            if (pendingSimDiag != null) {
                Utilities.stageQueue.cancelRunnable(pendingSimDiag);
                pendingSimDiag = null;
            }
            diagnostics.cleanup();
        });
    }

    /** {@code backgroundSeconds} is -1 on the first time after the start. */
    private void onForeground(int backgroundSeconds) {
        Utilities.stageQueue.postRunnable(() -> {
            if (!getUserConfig().isClientActivated() || !diagnostics.isEnabled()) {
                return;
            }
            diagnostics.add(diagEvent(backgroundSeconds < 0 ? SimBindDiagnostics.TRIGGER_FOREGROUND : SimBindDiagnostics.TRIGGER_RESUME));
        });
    }

    private void onSimEvent() {
        if (!getUserConfig().isClientActivated() || !diagnostics.isEnabled()) {
            return;
        }
        // one snapshot after the burst of state broadcasts of a change
        if (pendingSimDiag != null) {
            Utilities.stageQueue.cancelRunnable(pendingSimDiag);
        }
        pendingSimDiag = () -> {
            pendingSimDiag = null;
            diag(SimBindDiagnostics.TRIGGER_SUBSCRIPTION_CHANGED);
        };
        Utilities.stageQueue.postRunnable(pendingSimDiag, SIM_DEBOUNCE_MS);
    }

    public static void onAppForeground() {
        final long since = backgroundSince;
        final int backgroundSeconds = since == 0 ? -1 : (int) Math.max(0, (SystemClock.elapsedRealtime() - since) / 1000);
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                getInstance(a).onForeground(backgroundSeconds);
            }
        }
    }

    public static void onAppBackground() {
        backgroundSince = SystemClock.elapsedRealtime();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                final SimBindController c = getInstance(a);
                Utilities.stageQueue.postRunnable(() -> c.diag(SimBindDiagnostics.TRIGGER_BACKGROUND));
            }
        }
    }

    // endregion

    // region diagnostics

    private void diag(String trigger) {
        if (!diagnostics.isEnabled()) {
            return;
        }
        diagnostics.add(diagEvent(trigger));
    }

    /** A snapshot for the reported fingerprint, not the radio and not the server's last SIM state. */
    private TL_account.inputSimBindDiagnosticEvent diagEvent(String trigger) {
        final OpengramClientFingerprint.Identity identity = OpengramClientFingerprint.resolve(ApplicationLoader.applicationContext, currentAccount);
        final int now = (int) (System.currentTimeMillis() / 1000);
        return SimBindDiagnosticFabrication.event(identity.deviceModel, identity.timezone, trigger, now, Utilities.random);
    }

    // endregion

    // region SIM events

    private static volatile boolean simListenerRegistered;

    private static void ensureSimListener() {
        if (simListenerRegistered) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (simListenerRegistered) {
                return;
            }
            simListenerRegistered = true;
            final Context context = ApplicationLoader.applicationContext;
            if (!SimInfoReader.hasTelephony(context)) {
                return;
            }
            try {
                ContextCompat.registerReceiver(context, new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        dispatchSimEvent();
                    }
                }, new IntentFilter("android.intent.action.SIM_STATE_CHANGED"), ContextCompat.RECEIVER_NOT_EXPORTED);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            try {
                final SubscriptionManager sm = (SubscriptionManager) context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
                if (sm != null) {
                    final SubscriptionManager.OnSubscriptionsChangedListener listener = new SubscriptionManager.OnSubscriptionsChangedListener() {
                        private boolean first = true;

                        @Override
                        public void onSubscriptionsChanged() {
                            if (first) {
                                // the listener reports the current list right after registration
                                first = false;
                                return;
                            }
                            dispatchSimEvent();
                        }
                    };
                    if (Build.VERSION.SDK_INT >= 30) {
                        sm.addOnSubscriptionsChangedListener(context.getMainExecutor(), listener);
                    } else {
                        sm.addOnSubscriptionsChangedListener(listener);
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    private static void dispatchSimEvent() {
        Utilities.stageQueue.postRunnable(() -> {
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                final SimBindController c = Instance[a];
                if (c != null) {
                    c.onSimEvent();
                }
            }
        });
    }

    // endregion
}
