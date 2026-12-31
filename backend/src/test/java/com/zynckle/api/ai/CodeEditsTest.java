package com.zynckle.api.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodeEditsTest {
    private static String block(String search, String replace) { return "<<<<<<< SEARCH\n" + search + "=======\n" + replace + ">>>>>>> REPLACE\n"; }

    private static String apply(String raw, String original) {
        StringBuilder out = new StringBuilder(original);
        var edits = CodeEdits.parse(raw, original).edits();
        for (int i = edits.size() - 1; i >= 0; i--) out.replace(edits.get(i).start(), edits.get(i).end(), edits.get(i).text());
        return out.toString();
    }

    @Test
    void appliesSeveralBlocksInAnyOrderAndReadsTheNote() {
        String raw = "NOTE: Two fixes.\n```js\n" + block("c\n", "C\n") + block("a\n", "") + "```";
        assertEquals("b\nC\n", apply(raw, "a\nb\nc\n"));
        assertEquals("Two fixes.", CodeEdits.parse(raw, "a\nb\nc\n").note());
    }

    @Test
    void keepsWindowsLineEndingsAndAMissingFinalNewline() {
        assertEquals("a\r\nx\r\ny\r\nc", apply(block("b\n", "x\ny\n"), "a\r\nb\r\nc"));
        assertEquals("a\r\nC", apply(block("c\n", "C\n"), "a\r\nc"));
    }

    @Test
    void matchesWholeLinesOnly() {
        assertEquals("max = 1\nx = 2\n", apply(block("x = 1\n", "x = 2\n"), "max = 1\nx = 1\n"));
    }

    @Test
    void refusesAnythingItCannotPlaceExactly() {
        for (String raw : new String[] {
            block("missing\n", "x\n"), block("a\n", "x\n"), block("", "x\n"),
            block("b\n", "x\n").replace("\n", " "), block("b\n", "x\n") + "<<<<<<< SEARCH\nc\n=======\nhalf an ans",
            block("b\nc\n", "x\n") + block("c\n", "y\n") })
            assertThrows(IllegalArgumentException.class, () -> CodeEdits.parse(raw, "a\nb\nc\na\n"), raw);
    }

    @Test
    void writesAnEmptyFileAndAcceptsNoChange() {
        assertEquals("new\n", apply(block("", "new\n"), ""));
        assertTrue(CodeEdits.parse("NOTE: Already correct.", "a\n").edits().isEmpty());
    }
}
