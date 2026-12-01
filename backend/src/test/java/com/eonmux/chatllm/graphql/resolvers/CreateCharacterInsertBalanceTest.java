package com.eonmux.chatllm.graphql.resolvers;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The character INSERT statements carry long hand-written column and value
 * lists; adding a column without its placeholder (or its addValue) fails
 * only at runtime, on a save every character form performs. Read the source
 * and assert the three counts stay equal on every `character` insert.
 */
class CreateCharacterInsertBalanceTest {

    private static final Path RESOLVER = Path.of(
        "src/main/java/com/eonmux/chatllm/graphql/resolvers/MutationResolver.java");

    @Test
    void everyCharacterInsertBalancesColumnsPlaceholdersAndValues() throws Exception {
        assertTrue(Files.exists(RESOLVER), "run from the backend directory: " + RESOLVER);
        String source = Files.readString(RESOLVER);
        Matcher inserts = Pattern.compile("INSERT INTO `character` \\((.*?)\\)\\s*VALUES \\(([^)]*)\\)",
            Pattern.DOTALL).matcher(source);
        assertTrue(inserts.find(), "no character inserts found");
        int checked = 0;
        do {
            String columns = inserts.group(1);
            int columnCount = columns.replace('\n', ' ').split(",").length;
            int placeholderCount = inserts.group(2).split(",").length;
            assertEquals(columnCount, placeholderCount,
                "insert #" + (checked + 1) + " column/placeholder mismatch: " + columns);
            checked++;
            // Advance one character so an overlapping match cannot repeat forever.
        } while (inserts.find(inserts.end() - 1));
        assertTrue(checked >= 3, "expected at least the create, clone, and import inserts, got " + checked);
    }
}
