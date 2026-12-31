package com.zynckle.api.ai;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Turns the model's SEARCH/REPLACE blocks into exact positions in the original file, or refuses. */
final class CodeEdits {
    /** Replace characters start (inclusive) to end (exclusive) of the original with text. */
    record Edit(int start, int end, String text) {}
    record Result(String note, List<Edit> edits) {}

    private static final Pattern BLOCK = Pattern.compile("(?ms)^<{7} SEARCH[ \\t]*\\n(.*?)^={7}[ \\t]*\\n(.*?)^>{7} REPLACE[ \\t]*$");
    private static final Pattern OPENING = Pattern.compile("<{5,} ?SEARCH");

    private CodeEdits() {}

    /** The exception message is sent back to the model, and shown to the user when a retry also fails. */
    static Result parse(String raw, String original) {
        String answer = raw.replace("\r\n", "\n");
        // Match and write in the file's own line endings, so an edit never mixes them.
        boolean crlf = original.contains("\r\n") && !original.replace("\r\n", "").contains("\n");
        List<Edit> edits = new ArrayList<>();
        Matcher block = BLOCK.matcher(answer);
        int blocks = 0, noteEnd = answer.length();
        while (block.find()) {
            if (blocks++ == 0) noteEnd = block.start();
            String search = block.group(1), replace = block.group(2);
            if (search.equals(replace)) continue;
            edits.add(locate(original, crlf ? search.replace("\n", "\r\n") : search, crlf ? replace.replace("\n", "\r\n") : replace, blocks));
        }
        if (OPENING.matcher(answer).results().count() != blocks) throw new IllegalArgumentException("A block was cut short or not in the exact form. Put each marker on its own line and keep the change small.");
        edits.sort(Comparator.comparingInt(Edit::start));
        for (int i = 1; i < edits.size(); i++) if (edits.get(i).start() < edits.get(i - 1).end()) throw new IllegalArgumentException("Two blocks change the same lines. Merge them into one.");
        String note = answer.substring(0, noteEnd).replaceAll("(?m)^```.*$", "").replaceFirst("^\\s*NOTE:", "").trim();
        return new Result(note.substring(0, Math.min(1500, note.length())), edits);
    }

    private static Edit locate(String original, String search, String replace, int number) {
        if (search.isEmpty()) {
            if (original.isBlank()) return new Edit(0, original.length(), replace);
            throw new IllegalArgumentException("Block " + number + " has an empty SEARCH part. Copy the lines around the change.");
        }
        int found = -1, count = 0;
        for (int i = original.indexOf(search); i >= 0; i = original.indexOf(search, i + 1)) {
            if (i == 0 || original.charAt(i - 1) == '\n') { found = i; count++; } // whole lines only
        }
        String end = search.replaceFirst("\\r?\\n$", "");
        int last = original.length() - end.length();
        if (!original.endsWith("\n") && !end.isEmpty() && original.endsWith(end) && (last == 0 || original.charAt(last - 1) == '\n')) {
            found = last; count++; // the last line of a file without a final newline
            search = end;
            replace = replace.replaceFirst("\\r?\\n$", "");
        }
        if (count == 0) throw new IllegalArgumentException("The SEARCH part of block " + number + " does not match the file exactly. Copy whole lines, including their indentation.");
        if (count > 1) throw new IllegalArgumentException("The SEARCH part of block " + number + " appears " + count + " times. Include more surrounding lines so it is unique.");
        return new Edit(found, found + search.length(), replace);
    }
}
