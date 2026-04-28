package com.autosync;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("StateRegistry — mtime/size cache + write-ahead journal")
class StateRegistryTest {

    private SyncLogger logger;
    private StateRegistry registry;

    @BeforeEach
    void setUp() {
        logger   = new SyncLogger();
        registry = new StateRegistry(logger);
    }

    @AfterEach
    void tearDown() {
        logger.shutdown();
    }

    @Test
    @DisplayName("missing entry → isUnchanged returns false")
    void missingEntryIsNotUpToDate() {
        assertFalse(registry.isUnchanged("never-seen.txt", 1L, 100L));
    }

    @Test
    @DisplayName("update + matching mtime/size → isUnchanged returns true")
    void updatedEntryIsUpToDate() {
        registry.update("foo.md", 1700000000000L, 4096L);
        assertTrue(registry.isUnchanged("foo.md", 1700000000000L, 4096L));
    }

    @Test
    @DisplayName("mtime drift → isUnchanged returns false (forces re-hash)")
    void mtimeDriftInvalidates() {
        registry.update("foo.md", 1700000000000L, 4096L);
        assertFalse(registry.isUnchanged("foo.md", 1700000000001L, 4096L));
    }

    @Test
    @DisplayName("size change → isUnchanged returns false")
    void sizeChangeInvalidates() {
        registry.update("foo.md", 1700000000000L, 4096L);
        assertFalse(registry.isUnchanged("foo.md", 1700000000000L, 8192L));
    }

    @Test
    @DisplayName("remove evicts the entry")
    void removeEvictsEntry() {
        registry.update("foo.md", 1L, 1L);
        assertTrue(registry.isUnchanged("foo.md", 1L, 1L));
        registry.remove("foo.md");
        assertFalse(registry.isUnchanged("foo.md", 1L, 1L));
    }

    @Test
    @DisplayName("size() reflects insertions and removals")
    void sizeReflectsInsertionsAndRemovals() {
        assertEquals(0, registry.size());
        registry.update("a", 1L, 1L);
        registry.update("b", 1L, 1L);
        registry.update("c", 1L, 1L);
        assertEquals(3, registry.size());
        registry.remove("b");
        assertEquals(2, registry.size());
    }

    @Test
    @DisplayName("save → load round-trip preserves all entries")
    void saveAndLoadRoundTrip(@TempDir Path tmp) {
        Path journal = tmp.resolve(".sync_state.journal");

        registry.update("doc1.md",  1700000000001L, 1024L);
        registry.update("doc2.txt", 1700000000002L, 2048L);
        registry.update("doc3.csv", 1700000000003L, 4096L);

        assertTrue(registry.save(journal), "save() should report success");
        assertTrue(java.nio.file.Files.exists(journal), "journal file must exist");

        StateRegistry reloaded = new StateRegistry(logger);
        reloaded.load(journal);

        assertEquals(3, reloaded.size());
        assertTrue(reloaded.isUnchanged("doc1.md",  1700000000001L, 1024L));
        assertTrue(reloaded.isUnchanged("doc2.txt", 1700000000002L, 2048L));
        assertTrue(reloaded.isUnchanged("doc3.csv", 1700000000003L, 4096L));
    }

    @Test
    @DisplayName("load on missing journal does not throw and leaves registry empty")
    void loadMissingJournalIsSafe(@TempDir Path tmp) {
        registry.load(tmp.resolve("does-not-exist.journal"));
        assertEquals(0, registry.size());
    }

    @Test
    @DisplayName("load tolerates corrupt lines (fault-tolerant cold-start)")
    void loadSkipsCorruptLines(@TempDir Path tmp) throws Exception {
        Path journal = tmp.resolve("corrupt.journal");
        java.nio.file.Files.writeString(journal,
              "# header comment\n"
            + "good.txt\t1700000000000\t1024\n"
            + "garbage line with no delimiters\n"
            + "another\tnot-a-number\talso-bad\n"
            + "good2.txt\t1700000000111\t2048\n");
        registry.load(journal);
        assertEquals(2, registry.size());
        assertTrue(registry.isUnchanged("good.txt",  1700000000000L, 1024L));
        assertTrue(registry.isUnchanged("good2.txt", 1700000000111L, 2048L));
    }
}
