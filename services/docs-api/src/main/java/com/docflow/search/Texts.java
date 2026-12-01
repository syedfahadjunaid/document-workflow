package com.docflow.search;

import com.docflow.search.SearchDtos.Segment;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Text handling shared by extraction, indexing and highlighting.
 *
 * <p><b>Highlight markers.</b> OpenSearch marks the matching words in a snippet with "tags" we
 * choose. Instead of HTML ({@code <em>}), which the web app would have to inject as HTML (an XSS
 * risk, since the text comes from uploaded files), we use two characters from Unicode's private use
 * area, which never occur in real text, and turn the snippet into plain segments
 * ({@link #segments}): "this part matched, this part didn't". The browser renders them as text.
 * The markers are removed from everything we index, so a file can't fake a highlight.
 */
final class Texts {

    /** Starts a highlighted match (U+E000, private use). */
    static final char MATCH_START = '';
    /** Ends a highlighted match (U+E001, private use). */
    static final char MATCH_END = '';

    // NUL (Postgres text can't hold it) and the two highlight markers.
    private static final Pattern FORBIDDEN = Pattern.compile("[\\x00\\uE000\\uE001]");
    private static final Pattern HORIZONTAL_SPACE = Pattern.compile("[ \\t\\x0B\\f\\u00A0]+");
    private static final Pattern SPACE_AROUND_NEWLINE = Pattern.compile(" ?\\n ?");
    private static final Pattern BLANK_LINES = Pattern.compile("\\n{3,}");

    private Texts() {}

    /**
     * Extracted text, tidied for storage and indexing: no NUL or marker characters, single spaces,
     * at most one empty line in a row, nothing at either end. PDFs in particular come out of Tika
     * with lots of padding.
     */
    static String clean(CharSequence raw) {
        String text = raw.toString().replace("\r\n", "\n").replace('\r', '\n');
        text = FORBIDDEN.matcher(text).replaceAll("");
        text = HORIZONTAL_SPACE.matcher(text).replaceAll(" ");
        text = SPACE_AROUND_NEWLINE.matcher(text).replaceAll("\n");
        text = BLANK_LINES.matcher(text).replaceAll("\n\n");
        // Text cut off at the size limit may end with half of a two-part (surrogate pair) character.
        if (!text.isEmpty() && Character.isHighSurrogate(text.charAt(text.length() - 1))) {
            text = text.substring(0, text.length() - 1);
        }
        return text.strip();
    }

    /** A title or file name for the index: without the marker characters (or a file could fake a highlight). */
    static String withoutMarkers(String text) {
        return FORBIDDEN.matcher(text).replaceAll("");
    }

    /** A highlighted fragment from OpenSearch, split at the markers into matching and non-matching parts. */
    static List<Segment> segments(String fragment) {
        List<Segment> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean match = false;
        for (int i = 0; i < fragment.length(); i++) {
            char c = fragment.charAt(i);
            if (c == MATCH_START || c == MATCH_END) {
                if (!current.isEmpty()) {
                    segments.add(new Segment(current.toString(), match));
                    current.setLength(0);
                }
                match = c == MATCH_START;
            } else {
                current.append(c);
            }
        }
        if (!current.isEmpty()) {
            segments.add(new Segment(current.toString(), match));
        }
        return segments;
    }
}
