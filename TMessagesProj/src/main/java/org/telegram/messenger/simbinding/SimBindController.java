/*
 * Copyright (C) 2026-2027 Recultivation Technologies. All rights reserved
 * except the rights expressly granted by the license below.
 *
 * This file is part of OpenGram. It is free software. You may copy,
 * modify, and redistribute it only under the GNU General Public License
 * as published by the Free Software Foundation, either version 2 of the
 * License, or (at your option) any later version.
 *
 * You must keep this copyright notice and this license notice intact on
 * every copy and on every modified copy. You may not remove them, you may
 * not relicense this file, and you may not distribute it under terms that
 * take away the rights this license grants.
 *
 * This program is distributed WITHOUT ANY WARRANTY; without even the
 * implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR
 * PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package org.telegram.messenger.simbinding;

import android.os.SystemClock;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BaseController;
import org.telegram.messenger.OpengramClientFingerprint;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.tl.TL_account;

/**
 * SIM binding (India, DoT), diagnostics only: this client never binds, reports the SIM or freezes itself. It only
 * sends account.reportSimBindDiagnostics observations ({@link SimBindDiagnostics}) while the server enables them for
 * the account, at foreground, resume, background, login and logout. A real SIM change is not reported.
 *
 * Threading: everything runs on the stage queue; {@link #getState()} may be read from any thread.
 */
public class SimBindController extends BaseController {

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
}
