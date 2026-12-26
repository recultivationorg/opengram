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

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;

import org.telegram.messenger.OpengramGhostReads;
import org.telegram.messenger.OpengramSendDelay;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;

import java.util.ArrayList;

public class OpengramMetadataReductionActivity extends BaseFragment {

    private UniversalRecyclerView listView;

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(getString(R.string.MetadataReduction));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        FrameLayout contentView = new FrameLayout(context);
        listView = new UniversalRecyclerView(this, this::fillItems, this::onClick, null);
        listView.setSections();
        listView.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        contentView.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL));
        actionBar.setAdaptiveBackground(listView);
        return fragmentView = contentView;
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asCheck(1, getString(R.string.GhostMode)).setChecked(getUserConfig().ghostMode));
        items.add(UItem.asShadow(null));
        items.add(UItem.asCheck(2, getString(R.string.DelaySendingMessages)).setChecked(getUserConfig().delaySending));
        items.add(UItem.asShadow(getString(R.string.DelaySendingMessagesInfo)));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == 1) {
            toggleGhostMode();
        } else if (item.id == 2) {
            toggleDelaySending();
        }
    }

    private void toggleGhostMode() {
        if (!getUserConfig().ghostMode) {
            if (getParentActivity() == null) {
                refresh();
                return;
            }
            AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
            builder.setTitle(getString(R.string.GhostMode));
            builder.setMessage(getString(R.string.GhostModeAlert));
            builder.setPositiveButton(getString(R.string.OK), (dialogInterface, i) -> {
                getUserConfig().ghostMode = true;
                getUserConfig().saveConfig(false);
                OpengramGhostReads.onEnabled(currentAccount);
                getMessagesController().goOfflineForGhost();
                refresh();
            });
            builder.setNegativeButton(getString(R.string.Cancel), (dialogInterface, i) -> refresh());
            showDialog(builder.create());
        } else {
            getUserConfig().ghostMode = false;
            getUserConfig().saveConfig(false);
            OpengramGhostReads.clear(currentAccount);
            refresh();
        }
    }

    private void toggleDelaySending() {
        boolean enabled = !getUserConfig().delaySending;
        getUserConfig().delaySending = enabled;
        getUserConfig().saveConfig(false);
        if (!enabled) {
            OpengramSendDelay.releaseNow(currentAccount);
        }
        refresh();
    }

    private void refresh() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }
}
