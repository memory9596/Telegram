package org.telegram.ui.Components.blur3.utils;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;

import org.jspecify.annotations.Nullable;
import org.telegram.ui.Components.blur3.capture.IBlur3Capture;
import org.telegram.utils.glass.source.GlassSourceBitmap;
import org.telegram.ui.Components.chat.ViewPositionWatcher;

public class Blur3Utils {
    private Blur3Utils() {

    }

    private static final Matrix matrixTmp = new Matrix();

    public static boolean checkBitmapSourceMatrixScale(@Nullable GlassSourceBitmap source, @Nullable View view) {
        if (source == null || view == null || view.getWidth() == 0 || view.getHeight() == 0) {
            return false;
        }
        final Bitmap bitmap = source.getBitmap();
        if (bitmap == null || bitmap.isRecycled() || bitmap.getWidth() == 0 || bitmap.getHeight() == 0) {
            return false;
        }

        matrixTmp.reset();
        matrixTmp.setScale(
            (float) view.getWidth() / bitmap.getWidth(),
            (float) view.getHeight() / bitmap.getHeight());
        source.setMatrix(matrixTmp);

        return true;
    }

    public static void captureRelativeParent(IBlur3Capture capture, Canvas canvas, RectF position, View view, ViewGroup parent) {
        captureRelativeParent(capture, canvas, position, view, parent, 255);
    }
    public static void captureRelativeParent(IBlur3Capture capture, Canvas canvas, RectF position, View view, ViewGroup parent, int alpha) {
        if (alpha <= 0 || capture == null) {
            return;
        }

        final int saveCount = canvas.getSaveCount();
        final RectF local = acquireLocalRect();
        try {
            if (!ViewPositionWatcher.computeRectInParent(view, parent, local)) {
                return;
            }
            final float oX = local.left;
            final float oY = local.top;
            local.set(position);
            local.offset(-oX, -oY);

            if (oX != 0 || oY != 0) {
                canvas.save();
                canvas.translate(oX, oY);
            }
            if (alpha != 255) {
                canvas.saveLayerAlpha(local, alpha);
            }
            capture.capture(canvas, local);
        } finally {
            localDepth--;
            canvas.restoreToCount(saveCount);
        }
    }

    /** Draws a view's content into a capture, in the view's own coordinates; {@code local} is the capture's area there. */
    public interface LocalCapture {
        void capture(@NonNull Canvas canvas, @NonNull RectF local);
    }

    /**
     * Areas of nested relative and transformed captures: each active level owns its rectangle while inner calls run.
     * Shared scratch state is UI-thread only; callback rectangles are borrowed for the duration of the callback.
     */
    private static final java.util.ArrayList<RectF> localRects = new java.util.ArrayList<>();
    private static final Matrix inverseTmp = new Matrix();
    private static int localDepth;

    private static RectF acquireLocalRect() {
        if (localDepth == localRects.size()) {
            localRects.add(new RectF());
        }
        return localRects.get(localDepth++);
    }

    /**
     * Captures {@code view} as its parent draws it: {@code canvas} and {@code position} are in the parent's coordinates;
     * the view's left/top, scroll, transform (translation, scale, rotation about the pivot) and alpha are applied and
     * {@code content} draws in the view's coordinates. Nothing for a view that is not visible or fully transparent.
     */
    public static void captureTransformed(@NonNull Canvas canvas, @NonNull RectF position, @NonNull View view, @NonNull LocalCapture content) {
        if (view.getVisibility() != View.VISIBLE || view.getAlpha() <= 0f) {
            return;
        }
        final int saveCount = canvas.save();
        final RectF local = acquireLocalRect();
        try {
            canvas.translate(view.getLeft(), view.getTop());
            local.set(position);
            local.offset(-view.getLeft(), -view.getTop());
            final Matrix matrix = view.getMatrix();
            if (!matrix.isIdentity()) {
                canvas.concat(matrix);
                if (matrix.invert(inverseTmp)) {
                    inverseTmp.mapRect(local);
                }
            }
            final int scrollX = view.getScrollX(), scrollY = view.getScrollY();
            if (scrollX != 0 || scrollY != 0) {
                canvas.translate(-scrollX, -scrollY);
                local.offset(scrollX, scrollY);
            }
            final float alpha = view.getAlpha();
            if (alpha < 1f) {
                canvas.saveLayerAlpha(local, (int) (alpha * 255));
            }
            content.capture(canvas, local);
        } finally {
            localDepth--;
            canvas.restoreToCount(saveCount);
        }
    }

    /**
     * Draws a leaf view's own commands directly into a capture canvas without calling {@code ViewGroup.drawChild},
     * avoiding embedding a live reference to the view's hardware {@code RenderNode} inside offscreen blur/glass
     * layers (which would otherwise propagate scroll/animation damage into HWUI's {@code LayerUpdateQueue} every frame).
     */
    public static void drawLeafViewDirectly(@NonNull Canvas canvas, @NonNull View child, boolean clipToBounds) {
        if (child.getVisibility() != View.VISIBLE) {
            return;
        }
        final float alpha = child.getAlpha();
        if (alpha <= 0f) {
            return;
        }
        final int width = child.getWidth();
        final int height = child.getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        final int saveCount = canvas.save();
        try {
            canvas.translate(child.getLeft(), child.getTop());
            final Matrix matrix = child.getMatrix();
            if (!matrix.isIdentity()) {
                canvas.concat(matrix);
            }
            final int scrollX = child.getScrollX();
            final int scrollY = child.getScrollY();
            if (scrollX != 0 || scrollY != 0) {
                canvas.translate(-scrollX, -scrollY);
            }
            if (clipToBounds) {
                canvas.clipRect(scrollX, scrollY, scrollX + width, scrollY + height);
            }
            final Rect clipBounds = child.getClipBounds();
            if (clipBounds != null) {
                canvas.clipRect(clipBounds);
            }
            if (alpha < 1f) {
                canvas.saveLayerAlpha(scrollX, scrollY, scrollX + width, scrollY + height, Math.round(alpha * 255f));
            }
            child.draw(canvas);
        } finally {
            canvas.restoreToCount(saveCount);
        }
    }

    public static Drawable wrapCenteredDrawable(Drawable drawable, int w, int h) {
        return new Drawable() {
            @Override
            protected void onBoundsChange(@NonNull Rect bounds) {
                super.onBoundsChange(bounds);
                final int x = (bounds.width() - w) / 2;
                final int y = (bounds.height() - h) / 2;
                drawable.setBounds(x, y, x + w, y + h);
            }

            @Override
            public void draw(@NonNull Canvas canvas) {
                drawable.draw(canvas);
            }

            @Override
            public int getAlpha() {
                return drawable.getAlpha();
            }

            @Override
            public void setAlpha(int alpha) {
                drawable.setAlpha(alpha);
            }

            @Override
            public void setColorFilter(@androidx.annotation.Nullable ColorFilter colorFilter) {

            }

            @Override
            public int getOpacity() {
                return drawable.getOpacity();
            }
        };
    }
}
