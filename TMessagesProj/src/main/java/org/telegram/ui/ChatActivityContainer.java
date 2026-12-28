package org.telegram.ui;

import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.widget.FrameLayout;



import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.DrawerLayoutContainer;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BackButtonMenu;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.List;

public class ChatActivityContainer extends FrameLayout {

    public final ChatActivity chatActivity;
    private final INavigationLayout parentLayout;
    private boolean created;
    private boolean destroyed;
    private boolean isActive = true;

    public ChatActivityContainer(
        Context context,
        INavigationLayout parentLayout,
        Bundle args
    ) {
        super(context);
        this.parentLayout = parentLayout;

        chatActivity = new ChatActivity(args) {
            @Override
            public void setNavigationBarColor(int color) {}

            @Override
            protected void onSearchLoadingUpdate(boolean loading) {
                ChatActivityContainer.this.onSearchLoadingUpdate(loading);
            }
        };
        chatActivity.isInsideContainer = true;
    }

    private int topPadding;
    public void setTopPadding(int topPadding) {
        this.topPadding = topPadding;
    }

    protected void onSearchLoadingUpdate(boolean loading) {

    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        initChatActivity();
    }

    protected void initChatActivity() {
        if (destroyed) return;

        // The same saved-messages tab moves between media pages. Its fragment and
        // observers belong to the layout, not to each individual attachment.
        if (!created) {
            if (!chatActivity.onFragmentCreate()) return;
            created = true;
            chatActivity.setParentLayout(parentLayout);
            View fragmentView = chatActivity.createView(getContext());
            chatActivity.openedInstantly();
            addView(fragmentView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        }
        if (chatActivity.getChatListView() != null && topPadding != 0) {
            chatActivity.getChatListView().setPadding(0, topPadding, 0, 0);
        }
        updatePaused();
    }

    private void updatePaused() {
        if (!created || destroyed) return;
        chatActivity.setPaused(!isActive || !isAttachedToWindow()
                || chatActivity.getChatMode() == ChatActivity.MODE_SAVED && !isShown());
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        // The offscreen media page can stay attached with a GONE ancestor.
        if (created && chatActivity.getChatMode() == ChatActivity.MODE_SAVED) updatePaused();
    }

    public void onPause() {
        isActive = false;
        updatePaused();
    }

    public void onResume() {
        isActive = true;
        updatePaused();
    }

    @Override
    protected void onDetachedFromWindow() {
        // Search pagers own their activation across temporary detachments.
        if (created && !destroyed && chatActivity.getChatMode() == ChatActivity.MODE_SAVED) {
            chatActivity.setPaused(true);
        }
        super.onDetachedFromWindow();
    }

    public void onDestroy() {
        if (destroyed) return;
        destroyed = true;
        if (created) {
            chatActivity.setPaused(true);
            chatActivity.onFragmentDestroy();
            chatActivity.setParentLayout(null);
        }
    }
}
