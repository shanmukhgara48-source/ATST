package com.autosync;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises FileFilter's prefix/suffix/regex policy chain.  Reuses the
 * project's sync.config (loaded from the Maven working dir) — the defaults
 * include the ignore patterns we test below.
 */
@DisplayName("FileFilter — prefix / suffix / regex policy chain")
class FileFilterTest {

    private SyncLogger   logger;
    private ConfigLoader config;
    private FileFilter   filter;

    @BeforeEach
    void setUp() {
        logger = new SyncLogger();
        config = new ConfigLoader();
        filter = new FileFilter(config, logger);
    }

    @AfterEach
    void tearDown() {
        logger.shutdown();
    }

    @Test
    @DisplayName("dot-prefix file is ignored (.env, .DS_Store)")
    void hiddenDotPrefixIgnored(@TempDir Path tmp) throws Exception {
        Path env = Files.createFile(tmp.resolve(".env"));
        Path ds  = Files.createFile(tmp.resolve(".DS_Store"));
        assertTrue(filter.isIgnored(env));
        assertTrue(filter.isIgnored(ds));
    }

    @Test
    @DisplayName("editor-lock prefixes ('~', '#') are ignored")
    void editorLockPrefixesIgnored(@TempDir Path tmp) throws Exception {
        Path tilde = Files.createFile(tmp.resolve("~$report.docx"));
        Path emacs = Files.createFile(tmp.resolve("#temp.txt#"));
        assertTrue(filter.isIgnored(tilde));
        assertTrue(filter.isIgnored(emacs));
    }

    @Test
    @DisplayName("ignored suffixes (.tmp, .lock, .swp, .part, .synctmp)")
    void ignoredSuffixes(@TempDir Path tmp) throws Exception {
        for (String name : new String[]{
                "scratch.tmp", "build.lock", "edit.swp", "download.part", "x.synctmp"}) {
            Path p = Files.createFile(tmp.resolve(name));
            assertTrue(filter.isIgnored(p), "expected to ignore: " + name);
        }
    }

    @Test
    @DisplayName("regular source files pass through (not ignored)")
    void regularFilesAllowed(@TempDir Path tmp) throws Exception {
        for (String name : new String[]{
                "Main.java", "app.py", "report.md", "data.csv", "index.html"}) {
            Path p = Files.createFile(tmp.resolve(name));
            assertFalse(filter.isIgnored(p), "expected to allow: " + name);
        }
    }

    @Test
    @DisplayName("user regex patterns from sync.config: *.log, *.class are ignored")
    void userRegexPatternsApplied(@TempDir Path tmp) throws Exception {
        Path log   = Files.createFile(tmp.resolve("server.log"));
        Path clazz = Files.createFile(tmp.resolve("Foo.class"));
        assertTrue(filter.isIgnored(log));
        assertTrue(filter.isIgnored(clazz));
    }

    @Test
    @DisplayName("isLargeFile is false for small files")
    void smallFileIsNotLarge(@TempDir Path tmp) throws Exception {
        Path small = Files.createFile(tmp.resolve("small.txt"));
        Files.writeString(small, "hello world");
        assertFalse(filter.isLargeFile(small));
    }

    @Test
    @DisplayName("isLargeFile is false for non-existent paths (safe default)")
    void missingFileIsNotLarge(@TempDir Path tmp) {
        assertFalse(filter.isLargeFile(tmp.resolve("does-not-exist")));
    }
}
