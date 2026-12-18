// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/** The store's two drawn views: an app's icon (with the download's circle on it) and the GET button. */
final class StoreViews {
    private StoreViews() { }

    /** An app icon in the squircle's rounded square; while it downloads, a circle fills over it. */
    static final class Icon extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();
        private final RectF box = new RectF();
        private Bitmap bitmap;
        private String letter = "?";
        private float progress = -1f;  // -1: none; 0..1: the fraction downloaded

        Icon(Context c) { super(c); }

        void setBitmap(Bitmap b) { bitmap = b; invalidate(); }
        void setLetter(String name) { letter = name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(); invalidate(); }
        void setProgress(float p) { progress = p; invalidate(); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), r = Math.min(w, h) * 0.2237f;
            box.set(0, 0, w, h);
            clip.reset();
            clip.addRoundRect(box, r, r, Path.Direction.CW);
            c.save();
            c.clipPath(clip);
            if (bitmap != null) {
                c.drawBitmap(bitmap, null, box, paint);
            } else {
                paint.setColor(0xFFD1D1D6);
                c.drawRect(box, paint);
                paint.setColor(0xFFFFFFFF);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTypeface(Typeface.DEFAULT_BOLD);
                paint.setTextSize(h * 0.5f);
                c.drawText(letter, w / 2, h / 2 + h * 0.18f, paint);
            }
            if (progress >= 0f) {
                // Like the Home Screen's: the part still to come is dimmed, a pie that shrinks.
                paint.setColor(0x99000000);
                float sweep = 360f * (1f - Math.max(0f, Math.min(1f, progress)));
                RectF big = new RectF(-w * 0.2f, -h * 0.2f, w * 1.2f, h * 1.2f);
                c.drawArc(big, -90f + 360f - sweep, sweep, true, paint);
            }
            c.restore();
        }
    }

    /** GET as a pill; a circle with a ring while it downloads, as on iPadOS. */
    static final class Get extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private String label = "GET";
        private float progress = -1f;      // -1: the pill; 0..1 the ring; 2: working, no size known
        private long spun;

        Get(Context c) { super(c); }

        void setLabel(String s) { label = s; progress = -1f; invalidate(); }
        void setProgress(float p) { progress = p; invalidate(); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), d = getResources().getDisplayMetrics().density;
            if (progress < 0f) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0xFFE9E9EF);
                box.set(0, 0, w, h);
                c.drawRoundRect(box, h / 2, h / 2, paint);
                paint.setColor(0xFF007AFF);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTypeface(Typeface.DEFAULT_BOLD);
                paint.setTextSize(14 * d);
                c.drawText(label, w / 2, h / 2 + 5 * d, paint);
                return;
            }
            float size = Math.min(w, h) - 4 * d, cx = w / 2, cy = h / 2;
            box.set(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2.5f * d);
            paint.setColor(0xFFD1D1D6);
            c.drawOval(box, paint);
            paint.setColor(0xFF007AFF);
            paint.setStrokeCap(Paint.Cap.ROUND);
            if (progress <= 1f) {
                c.drawArc(box, -90f, 360f * progress, false, paint);
            } else {
                spun = (spun + 12) % 360;
                c.drawArc(box, spun, 90f, false, paint);
                postInvalidateOnAnimation();
            }
            paint.setStyle(Paint.Style.FILL);
            float q = size * 0.14f;  // the stop square
            c.drawRoundRect(new RectF(cx - q, cy - q, cx + q, cy + q), 2 * d, 2 * d, paint);
        }
    }
}
