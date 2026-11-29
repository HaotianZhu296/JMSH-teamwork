package edu.northeastern.cs5010.mhd.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Edge cases for the ACL parser and matcher, using small hand-written ACL
 * files instead of the real config/acl.conf (that one is covered by
 * BrokerAclValidatorTest).
 */
class BrokerAclValidatorRulesTest {

    @TempDir
    Path tempDir;

    private BrokerAclValidator validator;

    @BeforeEach
    void setUp() {
        validator = new BrokerAclValidator();
    }

    /** Writes the given ACL text to a temp file and loads it. */
    private void load(String aclText) throws IOException {
        Path acl = tempDir.resolve("acl.conf");
        Files.writeString(acl, aclText);
        validator.loadAclFile(acl);
    }

    // ---------- parsing ----------

    @Test
    void parsesAllPermissionKeywords() throws IOException {
        load("""
                user u
                topic read a/r
                topic write a/w
                topic readwrite a/rw
                topic deny a/d
                topic a/bare
                """);
        var entries = validator.getEntries();
        assertEquals(5, entries.size());
        assertEquals(BrokerAclValidator.Permission.READ, entries.get(0).permission());
        assertEquals(BrokerAclValidator.Permission.WRITE, entries.get(1).permission());
        assertEquals(BrokerAclValidator.Permission.READWRITE, entries.get(2).permission());
        assertEquals(BrokerAclValidator.Permission.DENY, entries.get(3).permission());
        // No keyword means readwrite (Mosquitto default)
        assertEquals(BrokerAclValidator.Permission.READWRITE, entries.get(4).permission());
        assertEquals("a/bare", entries.get(4).topic());
    }

    @Test
    void ignoresCommentsBlankLinesAndExtraWhitespace() throws IOException {
        load("""
                # comment

                   user   spaced
                     topic   read   x/y
                """);
        assertEquals(1, validator.getEntries().size());
        assertTrue(validator.canSubscribe("spaced", "x/y"));
    }

    @Test
    void topicBeforeAnyUserLineIsIgnored() throws IOException {
        load("""
                topic readwrite global/#
                user u
                topic read a
                """);
        assertEquals(1, validator.getEntries().size());
        assertFalse(validator.canPublish("u", "global/x"));
    }

    @Test
    void emptyFileGivesNoEntriesAndDeniesEverything() throws IOException {
        load("");
        assertTrue(validator.getEntries().isEmpty());
        assertFalse(validator.canPublish("anyone", "sensors/m1/telemetry"));
        assertFalse(validator.canSubscribe("anyone", "sensors/m1/telemetry"));
    }

    @Test
    void reloadingReplacesOldRules() throws IOException {
        load("user a\ntopic write t\n");
        assertTrue(validator.canPublish("a", "t"));
        load("user b\ntopic write t\n");
        assertFalse(validator.canPublish("a", "t"));
        assertTrue(validator.canPublish("b", "t"));
    }

    @Test
    void entriesListIsReadOnly() throws IOException {
        load("user a\ntopic write t\n");
        assertThrows(UnsupportedOperationException.class,
                () -> validator.getEntries().clear());
    }

    @Test
    void missingAclFileThrowsIOException() {
        assertThrows(IOException.class,
                () -> validator.loadAclFile(tempDir.resolve("does-not-exist.conf")));
    }

    // ---------- access decisions ----------

    @Test
    void readDoesNotImplyWriteAndWriteDoesNotImplyRead() throws IOException {
        load("""
                user u
                topic read r/topic
                topic write w/topic
                """);
        assertTrue(validator.canSubscribe("u", "r/topic"));
        assertFalse(validator.canPublish("u", "r/topic"));
        assertTrue(validator.canPublish("u", "w/topic"));
        assertFalse(validator.canSubscribe("u", "w/topic"));
    }

    @Test
    void readwriteAllowsBoth() throws IOException {
        load("user u\ntopic readwrite rw/#\n");
        assertTrue(validator.canSubscribe("u", "rw/a"));
        assertTrue(validator.canPublish("u", "rw/a"));
    }

    @Test
    void unknownUserIsDenied() throws IOException {
        load("user detector\ntopic read sensors/#\n");
        assertFalse(validator.canSubscribe("intruder", "sensors/m1/telemetry"));
        assertFalse(validator.canSubscribe("", "sensors/m1/telemetry"));
    }

    @Test
    void userNamesAreCaseSensitive() throws IOException {
        load("user detector\ntopic read sensors/#\n");
        assertFalse(validator.canSubscribe("Detector", "sensors/m1"));
    }

    @Test
    void rulesOfOneUserDoNotLeakToAnother() throws IOException {
        load("""
                user a
                topic write alerts/#
                user b
                topic read alerts/#
                """);
        assertFalse(validator.canPublish("b", "alerts/m1"));
        assertFalse(validator.canSubscribe("a", "alerts/m1"));
    }

    @Test
    void nullUserOrTopicIsDenied() throws IOException {
        load("user u\ntopic readwrite sensors/#\ntopic read a/+/b\n");
        assertFalse(validator.canPublish(null, "sensors/m1"));
        assertFalse(validator.canSubscribe("u", null));
        assertFalse(validator.canPublish("u", null));
    }

    @Test
    void denyRuleOverridesBroaderGrant() throws IOException {
        // DEFECT-1 (fixed): deny lines were parsed but never enforced.
        load("""
                user u
                topic readwrite sensors/#
                topic deny sensors/secret
                """);
        assertTrue(validator.canPublish("u", "sensors/m1"));
        assertFalse(validator.canPublish("u", "sensors/secret"));
        assertFalse(validator.canSubscribe("u", "sensors/secret"));
    }

    // ---------- topic wildcard matching ----------

    @Test
    void plusMatchesExactlyOneLevel() {
        assertTrue(BrokerAclValidator.topicMatches("+/telemetry", "m1/telemetry"));
        assertFalse(BrokerAclValidator.topicMatches("sensors/+", "sensors"));
        assertFalse(BrokerAclValidator.topicMatches("sensors/+", "sensors/a/b"));
        assertTrue(BrokerAclValidator.topicMatches("+/+", "a/b"));
    }

    @Test
    void hashDoesNotMatchSimilarPrefix() {
        // "sensors/#" must not match "sensorsX/..."
        assertFalse(BrokerAclValidator.topicMatches("sensors/#", "sensorsX/m1"));
        assertFalse(BrokerAclValidator.topicMatches("sensors/#", "sensorsX"));
    }

    @Test
    void bareHashMatchesEverything() {
        // DEFECT-2 (fixed): a lone "#" matched nothing.
        assertTrue(BrokerAclValidator.topicMatches("#", "sensors/m1/telemetry"));
        assertTrue(BrokerAclValidator.topicMatches("#", "alerts"));
    }

    @Test
    void plusAndHashCanBeCombined() {
        // DEFECT-2 (fixed): "sensors/+/#" never matched.
        assertTrue(BrokerAclValidator.topicMatches("sensors/+/#", "sensors/m1/telemetry"));
        assertTrue(BrokerAclValidator.topicMatches("sensors/+/#", "sensors/m1"));
        assertFalse(BrokerAclValidator.topicMatches("sensors/+/#", "alerts/m1/x"));
    }

    @Test
    void exactPatternDoesNotMatchLongerOrShorterTopic() {
        assertFalse(BrokerAclValidator.topicMatches("alerts/m1", "alerts/m1/extra"));
        assertFalse(BrokerAclValidator.topicMatches("alerts/m1", "alerts"));
    }
}
