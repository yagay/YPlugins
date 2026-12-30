package com.yagay.yplugins.yfloat;

import java.util.ArrayList;
import java.util.List;

/**
 * Source-accurate word selection for OCR output, ported from YSuite OcrSelectionText.
 * OCR text is the only authority for selected text; bounding boxes and group ids control
 * selection geometry, never whitespace. Pure Java so span mapping is regression-testable.
 */
final class OcrSelectionText {
    static final class Span {
        final String source;
        final int line;
        final int ordinal;
        final int start;
        final int end;

        Span(String source, int line, int ordinal, int start, int end) {
            this.source = source;
            this.line = line;
            this.ordinal = ordinal;
            this.start = start;
            this.end = end;
        }

        String text() { return source.substring(start, end); }
    }

    static List<Span> align(String source, List<String> tokens, int sourceLine) {
        if (source == null) source = "";
        if (tokens == null) return List.of();
        ArrayList<Span> result = new ArrayList<>(tokens.size());
        int cursor = 0;
        for (int i = 0; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (token == null || token.isBlank()) {
                result.add(null);
                continue;
            }
            int match = source.indexOf(token, cursor);
            if (match < 0) {
                result.add(null);
                continue;
            }
            result.add(new Span(source, sourceLine, i, match, match + token.length()));
            cursor = match + token.length();
        }
        return result;
    }

    static String selected(List<String> unitText, List<Span> spans,
                           List<Integer> indices, List<Integer> visualLines) {
        if (unitText == null || spans == null || indices == null || visualLines == null) return "";
        StringBuilder out = new StringBuilder();
        Span previous = null;
        int previousIndex = -1;
        int previousLine = -1;
        for (Integer boxed : indices) {
            if (boxed == null) continue;
            int index = boxed;
            if (index < 0 || index >= unitText.size() || index >= spans.size()
                    || index >= visualLines.size()) continue;
            String fallback = unitText.get(index);
            if (fallback == null || fallback.isBlank()) continue;
            Span current = spans.get(index);
            int line = visualLines.get(index);
            if (current != null) {
                boolean canBridge = previous != null && previousIndex + 1 == index
                        && current.line == previous.line
                        && current.source.equals(previous.source)
                        && current.ordinal == previous.ordinal + 1
                        && current.start >= previous.end;
                if (canBridge) out.append(current.source, previous.end, current.end);
                else {
                    if (out.length() > 0 && line != previousLine) out.append('\n');
                    out.append(current.text());
                }
            } else {
                if (out.length() > 0 && line != previousLine) out.append('\n');
                out.append(fallback);
            }
            previous = current;
            previousIndex = index;
            previousLine = line;
        }
        return out.toString().trim();
    }

    /** Splits OCR text into source-accurate word units with line metadata. */
    static List<String> tokens(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        int start = -1;
        for (int i = 0; i <= text.length(); i++) {
            char c = i < text.length() ? text.charAt(i) : ' ';
            boolean word = Character.isLetterOrDigit(c) || c == '_';
            if (word && start < 0) start = i;
            else if (!word && start >= 0) {
                out.add(text.substring(start, i));
                start = -1;
            }
            if (out.size() >= 2000) break;
        }
        return out;
    }

    private OcrSelectionText() {}
}
