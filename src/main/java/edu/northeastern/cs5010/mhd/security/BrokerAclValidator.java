package edu.northeastern.cs5010.mhd.security;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class BrokerAclValidator {

    public enum Permission { READ, WRITE, READWRITE, DENY }

    record AclEntry(String user, String topic, Permission permission) {}

    private final List<AclEntry> entries = new ArrayList<>();

    public void loadAclFile(Path aclFile) throws IOException {
        entries.clear();
        String currentUser = null;
        try (BufferedReader br = Files.newBufferedReader(aclFile)) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;

                if (line.startsWith("user ")) {
                    currentUser = line.substring(5).trim();
                } else if (line.startsWith("topic ") && currentUser != null) {
                    String rest = line.substring(6).trim();
                    Permission perm = Permission.READWRITE;
                    if (rest.startsWith("read ")) {
                        perm = Permission.READ;
                        rest = rest.substring(5).trim();
                    } else if (rest.startsWith("write ")) {
                        perm = Permission.WRITE;
                        rest = rest.substring(6).trim();
                    } else if (rest.startsWith("readwrite ")) {
                        perm = Permission.READWRITE;
                        rest = rest.substring(10).trim();
                    } else if (rest.startsWith("deny ")) {
                        perm = Permission.DENY;
                        rest = rest.substring(5).trim();
                    }
                    entries.add(new AclEntry(currentUser, rest, perm));
                }
            }
        }
    }

    public List<AclEntry> getEntries() {
        return Collections.unmodifiableList(entries);
    }

    public boolean canPublish(String user, String topic) {
        return isAllowed(user, topic, Permission.WRITE);
    }

    public boolean canSubscribe(String user, String topic) {
        return isAllowed(user, topic, Permission.READ);
    }

    private boolean isAllowed(String user, String topic, Permission needed) {
        if (user == null || topic == null) return false;   // unknown client / topic: deny
        List<AclEntry> matching = entries.stream()
                .filter(e -> e.user().equals(user) && topicMatches(e.topic(), topic))
                .toList();
        // A matching "deny" rule always wins, same as Mosquitto (DEFECT-1 fix).
        if (matching.stream().anyMatch(e -> e.permission() == Permission.DENY)) return false;
        return matching.stream().anyMatch(e -> e.permission() == needed
                || e.permission() == Permission.READWRITE);
    }

    /**
     * MQTT topic filter matching, compared level by level:
     * "+" matches exactly one level, "#" matches the rest (including the parent,
     * so "sensors/#" also matches "sensors"). Rewritten for DEFECT-2: the old
     * version did not handle a lone "#" or filters like "sensors/+/#".
     */
    static boolean topicMatches(String pattern, String topic) {
        String[] p = pattern.split("/", -1);   // -1 keeps empty levels, e.g. "a/"
        String[] t = topic.split("/", -1);
        for (int i = 0; i < p.length; i++) {
            if (p[i].equals("#")) return true;
            if (i >= t.length) return false;   // topic has fewer levels than the filter
            if (!p[i].equals("+") && !p[i].equals(t[i])) return false;
        }
        return p.length == t.length;           // topic must not have extra levels
    }
}
