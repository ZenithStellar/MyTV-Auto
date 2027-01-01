package my.astro.iptv;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

/**
 * v3.33.31 — the MyTV IPTV brand mark, redesigned to match the new launcher icon
 * (futuristic emblem: glowing gold crescent + 14-point Federal Star on a blue disc
 * inside a 14-segment ring, Jalur Gemilang ribbons, "MyTV IPTV" wordmark).
 * Drawn programmatically so it stays crisp at any density. Used as the logo-slot
 * placeholder for channels whose playlist entry carries no tvg-logo / group-logo.
 * All geometry is a fraction of the bounds, so the same instance scales from a
 * 34dp list slot up to dialog-sized uses.
 */
public class MyTvLogoDrawable extends Drawable {

    private static final int TILE_TOP = 0xFF142450;
    private static final int TILE_BOTTOM = 0xFF030510;
    private static final int GOLD_L = 0xFFFFEB9C;
    private static final int GOLD_M = 0xFFF7BC15;
    private static final int GOLD_D = 0xFFC98708;
    private static final int DISC_TOP = 0xFF2044A8;
    private static final int DISC_BOTTOM = 0xFF0B1B4D;
    private static final int DISC_RIM = 0xFF081129;
    private static final int RIBBON_RED = 0xFFE11D2E;
    private static final int RIBBON_WHITE = 0xFFE9EDF5;
    private static final int IPTV_BLUE = 0xFF9FB6E8;

    private final Paint pTile = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pRing = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDisc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDiscRim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pGold = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pRibbon = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pWord = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTag = new Paint(Paint.ANTI_ALIAS_FLAG);

    public MyTvLogoDrawable() {
        pRing.setStyle(Paint.Style.STROKE);
        pRing.setStrokeCap(Paint.Cap.ROUND);
        pDiscRim.setStyle(Paint.Style.STROKE);
        pRibbon.setStyle(Paint.Style.STROKE);
        pRibbon.setStrokeCap(Paint.Cap.ROUND);
        pWord.setFakeBoldText(true);
        pWord.setTextAlign(Paint.Align.CENTER);
        pTag.setFakeBoldText(true);
        pTag.setTextAlign(Paint.Align.CENTER);
        pTag.setColor(IPTV_BLUE);
    }

    @Override
    protected boolean onStateChange(int[] state) { return false; }

    @Override
    public boolean isStateful() { return false; }

    @Override
    public void draw(Canvas c) {
        android.graphics.Rect b = getBounds();
        int w = b.width(), h = b.height();
        if (w <= 0 || h <= 0) return;
        float side = Math.min(w, h);
        float cx = b.centerX(), cy = b.centerY();
        float left = cx - side / 2f, top = cy - side / 2f;

        // navy tile with vertical gradient
        pTile.setShader(new LinearGradient(left, top, left, top + side,
                TILE_TOP, TILE_BOTTOM, Shader.TileMode.CLAMP));
        float radius = side * 0.22f;
        c.drawRoundRect(new RectF(left, top, left + side, top + side), radius, radius, pTile);

        // emblem centre + soft gold glow
        float dcx = cx, dcy = top + side * 0.40f;
        pGlow.setShader(new RadialGradient(dcx, dcy, side * 0.36f,
                new int[]{0x80FFD34D, 0x00FFD34D}, new float[]{0f, 1f}, Shader.TileMode.CLAMP));
        c.drawCircle(dcx, dcy, side * 0.36f, pGlow);

        // 14-segment gold ring around the emblem
        float rr = side * 0.33f;
        pRing.setShader(new LinearGradient(dcx, dcy - rr, dcx, dcy + rr, GOLD_L, GOLD_D, Shader.TileMode.CLAMP));
        pRing.setStrokeWidth(Math.max(1f, side * 0.007f));
        RectF arcRect = new RectF(dcx - rr, dcy - rr, dcx + rr, dcy + rr);
        for (int k = 0; k < 14; k++) {
            float a0 = k * (360f / 14f) + 9f;
            float sweep = (360f / 14f) - 20f;
            c.drawArc(arcRect, a0, sweep, false, pRing);
        }

        // blue disc
        float disc = side * 0.26f;
        pDisc.setShader(new LinearGradient(dcx, dcy - disc, dcx, dcy + disc,
                DISC_TOP, DISC_BOTTOM, Shader.TileMode.CLAMP));
        c.drawCircle(dcx, dcy, disc, pDisc);
        pDiscRim.setColor(DISC_RIM);
        pDiscRim.setStrokeWidth(Math.max(1f, side * 0.008f));
        c.drawCircle(dcx, dcy, disc, pDiscRim);

        // gold crescent (two-circle even-odd) + 14-point Federal Star in its opening
        float cr = disc * 0.5f;
        float ccx = dcx - cr * 0.30f, ccy = dcy;
        pGold.setShader(new LinearGradient(ccx, ccy - cr, ccx, ccy + cr, GOLD_L, GOLD_D, Shader.TileMode.CLAMP));
        Path cres = new Path();
        cres.setFillType(Path.FillType.EVEN_ODD);
        cres.addCircle(ccx, ccy, cr, Path.Direction.CW);
        cres.addCircle(ccx + cr * 0.44f, ccy - cr * 0.10f, cr * 0.88f, Path.Direction.CW);
        c.drawPath(cres, pGold);
        Path star = new Path();
        float rOut = cr * 0.42f, sx = ccx + cr * 0.44f;
        for (int i = 0; i < 28; i++) {
            double ang = Math.toRadians(-90 + i * (360.0 / 28.0));
            double r = (i % 2 == 0) ? rOut : rOut * 0.47;
            float px = (float) (sx + r * Math.cos(ang)), py = (float) (ccy + r * Math.sin(ang));
            if (i == 0) star.moveTo(px, py); else star.lineTo(px, py);
        }
        star.close();
        c.drawPath(star, pGold);

        // Jalur Gemilang ribbons (7 strokes, red/white)
        pRibbon.setStrokeWidth(side * 0.016f);
        float x0 = left + side * 0.17f, x1 = left + side * 0.83f;
        for (int i = 0; i < 7; i++) {
            float y = top + side * (0.70f + i * 0.026f);
            float amp = side * (0.020f - i * 0.0014f);
            Path rib = new Path();
            rib.moveTo(x0, y);
            rib.cubicTo(cx - side * 0.124f, y - amp, cx + side * 0.124f, y + amp, x1, y - side * 0.0133f);
            int a = (int) Math.round((0.95f - i * 0.07f) * 255f);
            pRibbon.setColor((i % 2 == 0) ? RIBBON_RED : RIBBON_WHITE);
            pRibbon.setAlpha(Math.max(0, Math.min(255, a)));
            c.drawPath(rib, pRibbon);
        }
        pRibbon.setAlpha(255);

        // wordmark: gold "MyTV" + blue "IPTV"
        float wordSize = side * 0.10f, tagSize = side * 0.055f;
        float wordY = top + side * 0.955f;
        pWord.setTextSize(wordSize);
        pWord.setShader(new LinearGradient(cx, wordY - wordSize, cx, wordY, GOLD_L, GOLD_M, Shader.TileMode.CLAMP));
        pTag.setTextSize(tagSize);
        c.drawText("MyTV", cx, wordY, pWord);
        float w1 = pWord.measureText("MyTV"), w2 = pTag.measureText("IPTV");
        float xTag = cx + w1 / 2f + side * 0.02f + w2 / 2f;
        c.drawText("IPTV", xTag, wordY, pTag);
    }

    @Override
    public void setAlpha(int alpha) { }

    @Override
    public void setColorFilter(ColorFilter cf) { }

    @Override
    public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
