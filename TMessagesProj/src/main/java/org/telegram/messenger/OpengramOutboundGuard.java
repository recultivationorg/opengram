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

package org.telegram.messenger;

import android.app.NotificationManager;
import android.content.Context;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;

import org.telegram.ui.LaunchActivity;

/**
 * Final backstop for user-authored cloud sends. Interactive screens should
 * also preflight, but a caller that never does still cannot dispatch.
 */
public final class OpengramOutboundGuard {

    private OpengramOutboundGuard() {
    }

    public static boolean reject(int account, long dialogId) {
        OpengramSecurePolicy.Decision decision = OpengramSecureChannel.evaluate(account, dialogId);
        if (OpengramSecurePolicy.allowsCloudTransport(decision)) {
            return false;
        }
        AndroidUtilities.runOnUIThread(() -> showBlocked(account, dialogId));
        return true;
    }

    private static void showBlocked(int account, long dialogId) {
        Context context = ApplicationLoader.applicationContext;
        if (context == null) {
            return;
        }
        String text = LocaleController.getString(R.string.SecretChatRequiredReply);
        if (LaunchActivity.instance != null) {
            Toast.makeText(context, text, Toast.LENGTH_LONG).show();
            return;
        }
        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, NotificationsController.OTHER_NOTIFICATIONS_CHANNEL == null ? "Other3" : NotificationsController.OTHER_NOTIFICATIONS_CHANNEL)
            .setSmallIcon(R.drawable.notification)
            .setContentTitle(LocaleController.getString(R.string.ForceEndToEndEncryption))
            .setContentText(text)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH);
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(account * 100000 + (int) (dialogId ^ (dialogId >>> 32)), builder.build());
        }
    }
}
