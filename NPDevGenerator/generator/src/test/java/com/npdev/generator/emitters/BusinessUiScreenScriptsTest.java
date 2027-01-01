package com.npdev.generator.emitters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Plain-node checks of small functions of the generated screens. Each script takes the functions out of the template assets
 * by name (they hold no Mustache tag), so the shipped text is what runs.
 */
class BusinessUiScreenScriptsTest {

    /** Dates and numbers follow the region of the person's locale. */
    @Test
    void datesAndNumbersFollowThePersonsRegion() throws Exception {
        runNodeTest(Path.of("src/test/js/locale-region.test.cjs"));
    }

    /** The super user gets the Store, Box Inspector, Promotion and Executions links without any admin concept. */
    @Test
    void theSuperUserGetsTheFixedSurfacesWithoutAdminConcepts() throws Exception {
        runNodeTest(Path.of("src/test/js/shell-admin-links.test.cjs"));
    }

    /** A past value in a record's history is put back through the ordinary update, only by someone who may edit it. */
    @Test
    void aPastValueCanBeRestoredThroughTheOrdinaryUpdate() throws Exception {
        runNodeTest(Path.of("src/test/js/history-restore.test.cjs"));
    }

    /** After anonymising, the keyboard stays on the list on screen instead of falling to the page body. */
    @Test
    void anonymisingLeavesTheKeyboardOnTheList() throws Exception {
        runNodeTest(Path.of("src/test/js/anonymise-done.test.cjs"));
    }

    /** A panel's header leaves out a button the server would refuse this person. */
    @Test
    void aPanelHeaderShowsOnlyWhatTheServerOffers() throws Exception {
        runNodeTest(Path.of("src/test/js/panel-actions-offered.test.cjs"));
    }

    /** A lifecycle's status field offers only the moves this person may make from the record's state. */
    @Test
    void aStatusFieldOffersOnlyTheMovesThePersonMayMake() throws Exception {
        runNodeTest(Path.of("src/test/js/status-choices.test.cjs"));
    }

    /** My tasks, Executions and hand-made pages keep the app's own menu and the way home. */
    @Test
    void standalonePagesKeepTheAppsMenu() throws Exception {
        runNodeTest(Path.of("src/test/js/shell-app-nav.test.cjs"));
    }

    /** A concept's ready lists: who is offered each one, how it pages, and what an export of it holds. */
    @Test
    void readyListsAreOfferedPagedAndExportedAsTheQueryAnswers() throws Exception {
        runNodeTest(Path.of("src/test/js/ready-lists.test.cjs"));
    }

    /** Stored rich text is rebuilt from an allow-list: no handler, no attribute, no script address reaches the page. */
    @Test
    void richTextIsRebuiltFromAnAllowList() throws Exception {
        runNodeTest(Path.of("src/test/js/richtext-sanitize.test.cjs"));
    }

    private static void runNodeTest(Path nodeTest) throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        assertTrue(Files.exists(nodeTest), "the node test is part of the repo: " + nodeTest.toAbsolutePath());
        Process run = new ProcessBuilder("node", "--test", nodeTest.toAbsolutePath().toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes());
        assertTrue(run.waitFor(120, TimeUnit.SECONDS), "node --test timed out:\n" + output);
        assertEquals(0, run.exitValue(), output);
    }

    private static boolean nodeAvailable() {
        try {
            Process process = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
