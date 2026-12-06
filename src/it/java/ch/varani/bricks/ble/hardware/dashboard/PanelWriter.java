package ch.varani.bricks.ble.hardware.dashboard;

import java.util.ArrayList;
import java.util.List;

import com.googlecode.lanterna.SGR;
import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.graphics.TextGraphics;

/**
 * Collects the lines of a framed panel, then draws them in a rectangle of the
 * screen.
 *
 * <p>Lines are first collected with {@link #line}, {@link #blank} and
 * {@link #segments}, then drawn by {@link #draw()}. Collecting first lets a
 * panel report the height it needs ({@link #measure(int)}) and lets it scroll
 * when it is given less room than that: the lines before
 * {@link #startScrolling()} stay in place, the following ones scroll so that
 * the line marked with {@link #anchor()} (the selected port) remains visible,
 * and the hidden lines are announced with an {@code ↑}/{@code ↓} marker.
 *
 * <p>Lines that are too long are cut, so a panel never draws outside its
 * rectangle whatever the terminal size.
 *
 * <p>Thread safety: not thread-safe; use from the rendering thread only.
 */
final class PanelWriter {

    /** Colour of secondary text (labels, hints, identifiers). */
    static final TextColor DIM = TextColor.ANSI.WHITE;

    /** Colour of regular text. */
    static final TextColor NORMAL = TextColor.ANSI.WHITE_BRIGHT;

    /** A piece of a line, with its own colour. */
    record Segment(String text, TextColor color) {
    }

    private static final String FILLED = "█";
    private static final String EMPTY = "░";

    /** Rows taken by the top and bottom borders. */
    private static final int BORDER_ROWS = 2;

    /** Columns taken by the borders and their one-column padding. */
    private static final int BORDER_COLUMNS = 4;

    private final TextGraphics graphics;
    private final int left;
    private final int top;
    private final int width;
    private final int height;
    private final List<List<Segment>> lines = new ArrayList<>();
    private String title = "";
    private boolean active;
    private int scrollFrom = Integer.MAX_VALUE;
    private int anchor = -1;

    PanelWriter(final TextGraphics graphics, final int left, final int top, final int width, final int height) {
        this.graphics = graphics;
        this.left = left;
        this.top = top;
        this.width = width;
        this.height = height;
    }

    /**
     * Creates a writer that only counts lines, to find the height a panel needs.
     *
     * @param width panel width, borders included
     * @return a writer that must not be drawn
     */
    static PanelWriter measure(final int width) {
        return new PanelWriter(null, 0, 0, width, Integer.MAX_VALUE);
    }

    /** Usable text width inside the borders and their one-column padding. */
    int innerWidth() {
        return Math.max(0, width - BORDER_COLUMNS);
    }

    /**
     * Sets the title shown in the top border.
     *
     * @param newTitle panel title
     * @param highlighted {@code true} to highlight the frame (selected hub)
     */
    void frame(final String newTitle, final boolean highlighted) {
        this.title = newTitle;
        this.active = highlighted;
    }

    /**
     * Adds a line.
     *
     * @param text  text to write (cut to the panel width when drawn)
     * @param color foreground colour
     */
    void line(final String text, final TextColor color) {
        lines.add(List.of(new Segment(text, color)));
    }

    /**
     * Adds a line made of differently coloured pieces.
     *
     * @param pieces the pieces, drawn one after the other
     */
    void segments(final List<Segment> pieces) {
        lines.add(List.copyOf(pieces));
    }

    /** Adds an empty line. */
    void blank() {
        lines.add(List.of());
    }

    /** Marks the next line as the first one that may scroll out of view. */
    void startScrolling() {
        scrollFrom = lines.size();
    }

    /** Marks the next line as the one that must stay visible (selected port). */
    void anchor() {
        anchor = lines.size();
    }

    /**
     * Height the panel needs to show every line, borders included.
     *
     * @return number of rows
     */
    int neededHeight() {
        return lines.size() + BORDER_ROWS;
    }

    /** Draws the frame and as many lines as fit. */
    void draw() {
        drawFrame();
        final int capacity = Math.max(0, height - BORDER_ROWS);
        final List<List<Segment>> visible = visibleLines(capacity);
        for (int i = 0; i < visible.size(); i++) {
            drawLine(1 + i, visible.get(i));
        }
    }

    private List<List<Segment>> visibleLines(final int capacity) {
        if (lines.size() <= capacity) {
            return lines;
        }
        final int fixed = Math.min(scrollFrom, lines.size());
        if (fixed >= capacity) {
            return lines.subList(0, capacity);
        }
        final int room = capacity - fixed;
        final int scrolling = lines.size() - fixed;
        final int target = anchor >= fixed ? anchor - fixed : 0;
        final int first = Math.clamp(target - room / 2, 0, scrolling - room);
        final List<List<Segment>> result = new ArrayList<>(lines.subList(0, fixed));
        result.addAll(lines.subList(fixed + first, fixed + first + room));
        final int hiddenAbove = first;
        final int hiddenBelow = scrolling - first - room;
        if (hiddenAbove > 0 && room > 1) {
            result.set(fixed, List.of(new Segment("  ↑ " + hiddenAbove + " de plus", DIM)));
        }
        if (hiddenBelow > 0 && room > 1) {
            result.set(result.size() - 1, List.of(new Segment("  ↓ " + hiddenBelow + " de plus", DIM)));
        }
        return result;
    }

    private void drawFrame() {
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
    }

    private void drawLine(final int row, final List<Segment> pieces) {
        int column = 0;
        final int max = innerWidth();
        for (final Segment piece : pieces) {
            final String text = fit(piece.text(), max - column);
            if (text.isEmpty()) {
                break;
            }
            graphics.setForegroundColor(piece.color());
            graphics.putString(left + 2 + column, top + row, text);
            column += text.length();
        }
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
