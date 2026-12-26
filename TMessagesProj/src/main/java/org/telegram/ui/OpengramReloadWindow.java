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

package org.telegram.ui;

import android.app.Activity;
import android.view.Window;
import android.view.WindowManager;

final class OpengramReloadWindow {

    private int flags;
    private boolean applied;

    void acquire(Activity activity) {
        if (activity == null || applied) {
            return;
        }
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        flags = window.getAttributes().flags;
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        applied = true;
    }

    void release(Activity activity) {
        if (!applied) {
            return;
        }
        applied = false;
        if (activity == null) {
            return;
        }
        Window window = activity.getWindow();
        if (window != null && (flags & WindowManager.LayoutParams.FLAG_SECURE) == 0) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }
}
