package org.telegram.utils.pip;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;

/**
 * Full-window layer on top of the activity decor view. While the activity is entering
 * system PiP the render target sits exactly at the source rect hint; once the window
 * has shrunk to PiP size it fills the whole window.
 */
@SuppressLint("ViewConstructor")
final class SystemPipLayout extends ViewGroup {
    private final Activity activity;
    private final Rect sourceRect = new Rect();
    private final int[] location = new int[2];
    private @Nullable View target;

    private int originalWidth, originalHeight;
    private boolean isViewInPip;

    SystemPipLayout(Activity activity) {
        super(activity);
        this.activity = activity;
        setWillNotDraw(false);
    }

    // Snapshot the size with the hint, not during a later measure: the window can
    // resize before either the mode callback or the first layout of the target.
    void setSourceRect(@NonNull Rect hint) {
        sourceRect.set(hint);
        originalWidth = getWidth() > 0 ? getWidth() : getRootView().getWidth();
        originalHeight = getHeight() > 0 ? getHeight() : getRootView().getHeight();
    }

    boolean getVideoBoundsOnScreen(@NonNull Rect out) {
        if (sourceRect.isEmpty()) {
            return false;
        }
        if (isViewInPip) {
            getLocationOnScreen(location);
            out.set(0, 0, getWidth(), getHeight());
        } else {
            getRootView().getLocationOnScreen(location);
            out.set(sourceRect);
        }
        out.offset(location[0], location[1]);
        return true;
    }

    void setTarget(@Nullable View target) {
        if (this.target != null && this.target != target) {
            removeView(this.target);
        }
        this.target = target;
        if (target == null) {
            isViewInPip = false;
            sourceRect.setEmpty();
        }
        if (target != null && target.getParent() != this) {
            AndroidUtilities.removeFromParent(target);
            addView(target);
        }
        requestLayout();
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        final int width = MeasureSpec.getSize(widthMeasureSpec);
        final int height = MeasureSpec.getSize(heightMeasureSpec);
        // The resize and the mode callback can arrive in either order. Never place
        // the video outside an already shrunken PiP window for the intervening frame.
        final boolean smaller = width < originalWidth || height < originalHeight;
        isViewInPip = target != null && smaller && (AndroidUtilities.isInPictureInPictureMode(activity)
                || (width < originalWidth && height < originalHeight && !sourceRect.isEmpty()
                    && (sourceRect.right > width || sourceRect.bottom > height)));
        setMeasuredDimension(width, height);

        if (target != null) {
            final boolean fill = isViewInPip || sourceRect.isEmpty();
            target.measure(
                MeasureSpec.makeMeasureSpec(fill ? width : sourceRect.width(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(fill ? height : sourceRect.height(), MeasureSpec.EXACTLY)
            );
        }
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        if (target == null) {
            return;
        }
        if (isViewInPip || sourceRect.isEmpty()) {
            target.layout(0, 0, r - l, b - t);
        } else {
            // The hint is relative to the decor, not to this child of the decor.
            getLocationInWindow(location);
            target.layout(sourceRect.left - location[0], sourceRect.top - location[1],
                    sourceRect.right - location[0], sourceRect.bottom - location[1]);
        }
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        if (target != null && isViewInPip) {
            canvas.drawColor(0xFF000000);
        }
    }
}
