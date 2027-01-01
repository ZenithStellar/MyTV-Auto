package my.astro.iptv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.view.Gravity;

/**
 * v3.26 — control-bar iconography.
 *
 * Replaces the emoji glyphs (⏮ ⏭ ⧉ ↻ ⚙ ⛶) previously set as Button text. Emoji are a
 * CONTENT decision, not a UI one: they carry their own colour, baseline offset and
 * weight, they differ per device and OEM, and on several Android builds they render as
 * tofu boxes. That is exactly what the control bar looked like.
 *
 * These are drawn with Canvas on a fixed 24dp grid, so every icon shares one stroke
 * weight and one optical size regardless of DPI, font pack or locale.
 *
 * Usage:
 *   vectorIcon(btn, Icon.PIP);
 *   tile(btn, VectorIcon.pressed(context));
 */
public final class VectorIcon extends Drawable {

    public enum Icon { PREV, NEXT, PIP, FULLSCREEN, COLLAPSE, GEAR, REFRESH, SEARCH, CLOSE, CHECK, ARROW_UP, ARROW_DOWN, LIST }

    /** Stroke colour for a resting icon. */
    private static final int COL = Color.parseColor("#E6EAF2");
    /** Matches the tile fill so the gear bore reads as a hole, not a dot. */
    private static final int TILE_FILL = Color.parseColor("#1A1F2B");

    private final Icon icon;
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private int tint = COL;

    public VectorIcon(Icon icon) {
        this.icon = icon;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(tint);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(tint);
    }

    /** Recolour in place (used for the pressed state). */
    public void setTint(int color) {
        this.tint = color;
        stroke.setColor(color);
        fill.setColor(color);
        invalidateSelf();
    }

    @Override
    public void draw(Canvas c) {
        RectF b = new RectF(getBounds());
        final float grid = Math.min(b.width(), b.height()) / 24f;   // 24dp design grid
        final float cx = b.centerX(), cy = b.centerY();

        // normalise: scale so this icon's own extent reaches OPTICAL
        final float s = grid * (OPTICAL / 2f) / halfExtent(icon);
        stroke.setStrokeWidth(2f * grid);

        switch (icon) {
            case PREV:       drawSkip(c, cx, cy, s, false); break;
            case NEXT:       drawSkip(c, cx, cy, s, true);  break;
            case PIP:        drawPip(c, cx, cy, s);         break;
            case FULLSCREEN: drawBrackets(c, cx, cy, s, true);  break;
            case COLLAPSE:   drawBrackets(c, cx, cy, s, false); break;
            case GEAR:       drawGear(c, cx, cy, s);        break;
            case REFRESH:    drawRefresh(c, cx, cy, s);     break;
            // v3.28.7 — search-field glyphs. Drawn in absolute grid units (no optical
            // normalisation) because they sit inline inside a text field and must match
            // the cap height of 14sp body text, not the 24dp control bar.
            case SEARCH:     drawSearch(c, b, grid);        break;
            case CLOSE:      drawClose(c, b, grid);         break;
            case CHECK:      drawCheck(c, b, grid);         break;
            case ARROW_UP:   drawArrow(c, b, grid, true);   break;
            case ARROW_DOWN: drawArrow(c, b, grid, false);  break;
            case LIST:       drawList(c, b, grid);          break;
        }
    }

    /** Three rows with leading dots — the channel-list affordance. */
    private void drawList(Canvas c, RectF b, float grid) {
        stroke.setStrokeWidth(1.9f * grid);
        for (int i = 0; i < 3; i++) {
            float y = (7.5f + i * 4.5f) * grid;
            c.drawCircle(b.left + 5.4f * grid, b.top + y, 0.9f * grid, stroke);
            c.drawLine(b.left + 9.4f * grid, b.top + y,
                       b.left + 18.6f * grid, b.top + y, stroke);
        }
    }

    /** Tick, for "you're up to date" states. */
    private void drawCheck(Canvas c, RectF b, float grid) {
        stroke.setStrokeWidth(2.4f * grid);
        Path p = path;
        p.reset();
        p.moveTo(b.left + 6.6f * grid, b.top + 12.6f * grid);
        p.lineTo(b.left + 10.4f * grid, b.top + 16.4f * grid);
        p.lineTo(b.left + 17.6f * grid, b.top + 8.2f * grid);
        c.drawPath(p, stroke);
    }

    /** Up/down arrow, for backup and restore. */
    private void drawArrow(Canvas c, RectF b, float grid, boolean up) {
        stroke.setStrokeWidth(2.2f * grid);
        float tip = up ? 6.4f : 17.6f;
        float tail = up ? 18f : 6.4f;
        float wing = up ? 11.6f : 12.4f;
        float head = up ? 6.2f : 17.8f;
        c.drawLine(b.left + 12f * grid, b.top + tail * grid,
                   b.left + 12f * grid, b.top + tip * grid, stroke);
        c.drawLine(b.left + 6.6f * grid, b.top + wing * grid,
                   b.left + 12f * grid, b.top + head * grid, stroke);
        c.drawLine(b.left + 17.4f * grid, b.top + wing * grid,
                   b.left + 12f * grid, b.top + head * grid, stroke);
    }

    /** Magnifier: ring plus a 45° handle, sized to read at 18dp. */
    private void drawSearch(Canvas c, RectF b, float grid) {
        stroke.setStrokeWidth(1.9f * grid);
        float rx = b.left + 10.4f * grid;
        float ry = b.top + 10.4f * grid;
        float r = 6.1f * grid;
        c.drawCircle(rx, ry, r, stroke);
        c.drawLine(rx + r * 0.72f, ry + r * 0.72f,
                   b.left + 20.6f * grid, b.top + 20.6f * grid, stroke);
    }

    /** Diagonal cross, the standard "clear" affordance. */
    private void drawClose(Canvas c, RectF b, float grid) {
        stroke.setStrokeWidth(1.9f * grid);
        float a = 7.4f * grid, z = 16.6f * grid;
        c.drawLine(b.left + a, b.top + a, b.left + z, b.top + z, stroke);
        c.drawLine(b.left + z, b.top + a, b.left + a, b.top + z, stroke);
    }

    /**
     * v3.26.2 - one optical size for the whole set.
     *
     * Drawn as authored, the icons filled wildly different areas: PIP spanned 19dp
     * across a 24dp grid while the gear spanned only 15dp, so the gear looked shrunken
     * beside its neighbours even though both were centred. Every icon is now scaled by
     * the factor that brings its own extent to OPTICAL (20dp of the 24dp grid).
     */
    private static final float OPTICAL = 20f;

    /** Half-extent of each icon as authored, in 24dp-grid units. */
    private static float halfExtent(Icon i) {
        switch (i) {
            case PREV:
            case NEXT:       return 7.0f;   // bar+triangle reach
            case PIP:        return 9.5f;   // outer frame
            case FULLSCREEN:
            case COLLAPSE:   return 8.5f;   // corner brackets
            case GEAR:       return 9.0f;   // tooth tips
            case REFRESH:    return 8.0f;   // arc radius
            default:         return 9.0f;
        }
    }

    /** |◀ and ▶| — bar plus triangle, the standard step glyph. */
    private void drawSkip(Canvas c, float cx, float cy, float s, boolean forward) {
        float h = 7f * s;          // half height
        float w = 5.5f * s;        // triangle depth
        float barW = 1.8f * s;
        float dir = forward ? 1f : -1f;

        path.reset();
        path.moveTo(cx - dir * 1f * s, cy - h);
        path.lineTo(cx - dir * 1f * s, cy + h);
        path.lineTo(cx + dir * (w), cy);
        path.close();
        c.drawPath(path, fill);

        float barX = cx + dir * (w + 1.4f * s);
        c.drawRoundRect(new RectF(barX - barW / 2f, cy - h,
                                   barX + barW / 2f, cy + h), barW / 2f, barW / 2f, fill);
    }

    /** Outlined frame with a filled inset screen bottom-right — canonical PiP. */
    private void drawPip(Canvas c, float cx, float cy, float s) {
        RectF outer = new RectF(cx - 9.5f * s, cy - 7f * s, cx + 9.5f * s, cy + 7f * s);
        c.drawRoundRect(outer, 2f * s, 2f * s, stroke);
        RectF inner = new RectF(cx + 0.5f * s, cy + 0.5f * s,
                                cx + 7.5f * s, cy + 5.5f * s);
        c.drawRoundRect(inner, 1.2f * s, 1.2f * s, fill);
    }

    /**
     * Corner brackets. expand=true points them outward (enter fullscreen);
     * expand=false points them inward (leave fullscreen). Direction is the whole
     * meaning, so both variants are drawn from one routine.
     */
    private void drawBrackets(Canvas c, float cx, float cy, float s, boolean expand) {
        float half = 8.5f * s;
        float arm = 5f * s;
        for (int sx = -1; sx <= 1; sx += 2) {
            for (int sy = -1; sy <= 1; sy += 2) {
                float x = cx + sx * half, y = cy + sy * half;
                path.reset();
                if (expand) {
                    path.moveTo(x - sx * arm, y);
                    path.lineTo(x, y);
                    path.lineTo(x, y - sy * arm);
                } else {
                    // arms run toward the centre instead of away from it
                    path.moveTo(x, y);
                    path.lineTo(x + sx * arm, y);
                    path.moveTo(x, y);
                    path.lineTo(x, y + sy * arm);
                }
                c.drawPath(path, stroke);
            }
        }
    }

    /**
     * Even 8-tooth cog. Thebore is painted in the tile colour so it reads as a hole
     * rather than a dot; any tile colour change must update TILE_FILL too.
     */
    private void drawGear(Canvas c, float cx, float cy, float s) {
        float rout = 9f * s, rbody = 6.6f * s, rbore = 2.8f * s;
        c.drawCircle(cx, cy, rbody, fill);
        float toothW = 2.9f * s, toothH = rout - rbody + 1.2f * s;
        for (int i = 0; i < 8; i++) {
            double a = Math.PI * 2 * i / 8 - Math.PI / 2;
            c.save();
            c.rotate((float) Math.toDegrees(a), cx, cy);
            c.drawRoundRect(new RectF(cx - toothW / 2f, cy - rbody - toothH + 1f * s,
                                       cx + toothW / 2f, cy - rbody + 1.2f * s),
                    toothW / 3f, toothW / 3f, fill);
            c.restore();
        }
        fill.setColor(TILE_FILL);
        c.drawCircle(cx, cy, rbore, fill);
        fill.setColor(tint);
    }

    /** Two chasing arrows — unambiguous reload, unlike a single rotate arc. */
    private void drawRefresh(Canvas c, float cx, float cy, float s) {
        float r = 8f * s;
        RectF box = new RectF(cx - r, cy - r, cx + r, cy + r);
        // two 120-degree arcs with a gap between them
        c.drawArc(box, 200f, 120f, false, stroke);
        c.drawArc(box, 20f, 120f, false, stroke);
        // arrowheads at each arc end
        arrowHead(c, cx, cy, r, 320f, s);
        arrowHead(c, cx, cy, r, 140f, s);
    }

    private void arrowHead(Canvas c, float cx, float cy, float r, float deg, float s) {
        double a = Math.toRadians(deg);
        float px = cx + r * (float) Math.cos(a);
        float py = cy + r * (float) Math.sin(a);
        float tx = (float) -Math.sin(a), ty = (float) Math.cos(a);
        float nx = (float) Math.cos(a), ny = (float) Math.sin(a);
        float t = 4f * s;
        path.reset();
        path.moveTo(px + tx * t, py + ty * t);
        path.lineTo(px - nx * t * 0.8f, py - ny * t * 0.8f);
        path.lineTo(px + nx * t * 0.8f, py + ny * t * 0.8f);
        path.close();
        c.drawPath(path, fill);
    }

    @Override public void setAlpha(int a) { stroke.setAlpha(a); fill.setAlpha(a); }
    @Override public void setColorFilter(android.graphics.ColorFilter cf) {
        stroke.setColorFilter(cf); fill.setColorFilter(cf);
    }
    @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }

    /** Attach a vector icon to a button, centred in its tile. */
    public static void attach(android.widget.Button b, Icon icon) {
        VectorIcon d = new VectorIcon(icon);
        int size = Math.round(20 * b.getResources().getDisplayMetrics().density);
        d.setBounds(0, 0, size, size);
        b.setCompoundDrawables(d, null, null, null);
        b.setGravity(Gravity.CENTER);
        b.setText("");
    }

    // ---------- tiles ----------

    private static final int TILE_BG     = Color.parseColor("#1A1F2B");
    private static final int TILE_BORDER = Color.parseColor("#2A3142");
    private static final int TILE_PRESS  = Color.parseColor("#252C3A");

    private static GradientDrawable tileShape(int fill, int radiusDp, Context ctx) {
        float r = radiusDp * ctx.getResources().getDisplayMetrics().density;
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(r);
        g.setColor(fill);
        g.setStroke(Math.max(1, Math.round(ctx.getResources().getDisplayMetrics().density)),
                TILE_BORDER);
        return g;
    }

    /** Resting tile: soft dark fill + 1px hairline border. */
    public static GradientDrawable tile(Context ctx) {
        return tileShape(TILE_BG, 10, ctx);
    }

    /** Pressed tile: same shape, lifted fill (no border change, so nothing jumps). */
    public static GradientDrawable tilePressed(Context ctx) {
        return tileShape(TILE_PRESS, 10, ctx);
    }

    /** Ripple over the tile, so touch feedback works without changing the shape. */
    public static Drawable touchable(Context ctx, GradientDrawable shape) {
        android.graphics.drawable.RippleDrawable rip =
                new android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf(0x33FFFFFF),
                        shape, null);
        return rip;
    }
}
