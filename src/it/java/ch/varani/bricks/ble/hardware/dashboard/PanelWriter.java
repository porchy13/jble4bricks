package ch.varani.bricks.ble.hardware.dashboard;

import com.googlecode.lanterna.SGR;
import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.graphics.TextGraphics;

/**
 * Draws a framed panel in a rectangle of the screen, one line at a time.
 *
 * <p>Lines that do not fit (too long, or below the bottom border) are cut, so a
 * panel never draws outside its rectangle whatever the terminal size.
 *
 * <p>Thread safety: not thread-safe; use from the rendering thread only.
 */
final class PanelWriter {

    /** Colour of secondary text (labels, hints, identifiers). */
    static final TextColor DIM = TextColor.ANSI.WHITE;

    /** Colour of regular text. */
    static final TextColor NORMAL = TextColor.ANSI.WHITE_BRIGHT;

    private static final String FILLED = "█";
    private static final String EMPTY = "░";

    private final TextGraphics graphics;
    private final int left;
    private final int top;
    private final int width;
    private final int height;
    private int row;

    PanelWriter(final TextGraphics graphics, final int left, final int top, final int width, final int height) {
        this.graphics = graphics;
        this.left = left;
        this.top = top;
        this.width = width;
        this.height = height;
        this.row = 1;
    }

    /** Usable text width inside the borders and their one-column padding. */
    int innerWidth() {
        return Math.max(0, width - 4);
    }

    /**
     * Draws the frame with a title in the top border.
     *
     * @param title  panel title
     * @param active {@code true} to highlight the frame (selected hub)
     */
    void frame(final String title, final boolean active) {
        final TextColor color = active ? TextColor.ANSI.CYAN_BRIGHT : TextColor.ANSI.WHITE;
        graphics.setForegroundColor(color);
        if (active) {
            graphics.enableModifiers(SGR.BOLD);
        }
        final int inner = width - 2;
        final String label = fit(" " + title + " ", Math.max(0, inner - 2));
        graphics.putString(left, top, "┌─" + label + "─".repeat(Math.max(0, inner - 1 - label.length())) + "┐");
        for (int r = 1; r < height - 1; r++) {
            graphics.putString(left, top + r, "│");
            graphics.putString(left + width - 1, top + r, "│");
        }
        graphics.putString(left, top + height - 1, "└" + "─".repeat(Math.max(0, inner)) + "┘");
        graphics.disableModifiers(SGR.BOLD);
        row = 1;
    }

    /**
     * Writes the next line of the panel.
     *
     * @param text  text to write (cut to the panel width)
     * @param color foreground colour
     */
    void line(final String text, final TextColor color) {
        if (row >= height - 1) {
            return;
        }
        graphics.setForegroundColor(color);
        graphics.putString(left + 2, top + row, fit(text, innerWidth()));
        row++;
    }

    /** Leaves an empty line. */
    void blank() {
        row++;
    }

    /**
     * Renders a 0–100 % gauge.
     *
     * @param percent value, or a negative number when unknown
     * @param barWidth number of cells
     * @return the gauge text, e.g. {@code [████░░░░]}
     */
    static String percentBar(final int percent, final int barWidth) {
        final int fill = percent < 0 ? 0 : Math.min(100, percent) * barWidth / 100;
        return "[" + FILLED.repeat(fill) + EMPTY.repeat(barWidth - fill) + "]";
    }

    /**
     * Renders a −100..+100 % gauge centred on zero.
     *
     * @param speed    signed value
     * @param barWidth number of cells (rounded down to an even number)
     * @return the gauge text, e.g. {@code [░░░░|██░░]}
     */
    static String speedBar(final int speed, final int barWidth) {
        final int half = Math.max(1, barWidth / 2);
        final int fill = Math.min(100, Math.abs(speed)) * half / 100;
        final String leftPart = speed < 0
                ? EMPTY.repeat(half - fill) + FILLED.repeat(fill)
                : EMPTY.repeat(half);
        final String rightPart = speed > 0
                ? FILLED.repeat(fill) + EMPTY.repeat(half - fill)
                : EMPTY.repeat(half);
        return "[" + leftPart + "|" + rightPart + "]";
    }

    /**
     * Cuts {@code text} to {@code max} columns, adding an ellipsis when cut.
     *
     * @param text text to cut
     * @param max  maximum length
     * @return the text, at most {@code max} characters long
     */
    static String fit(final String text, final int max) {
        if (max <= 0) {
            return "";
        }
        if (text.length() <= max) {
            return text;
        }
        return text.substring(0, max - 1) + "…";
    }
}
