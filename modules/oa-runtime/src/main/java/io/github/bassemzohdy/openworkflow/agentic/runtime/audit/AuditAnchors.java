package io.github.bassemzohdy.openworkflow.agentic.runtime.audit;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jboss.logging.Logger;

/**
 * Keeps the last sequence and hash of every audit chain outside of the database, one new file for each check
 * (docs/audit.md, section 4). Whoever can change the database can rewrite a chain together with its recorded head, but it no
 * longer fits these files. They have to be where that person cannot change them.
 */
public final class AuditAnchors {
    private static final Logger LOG = Logger.getLogger(AuditAnchors.class);
    private static final String PREFIX = "audit-heads-";
    private static final String END = "# complete";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss.nnnnnnnnn'Z'").withZone(ZoneOffset.UTC);

    /** The event that a chain ended with. */
    public record Head(long sequence, String hash) {
    }

    private final Path directory;

    /** @param directory has to exist, and this process has to be allowed to create files in it */
    public AuditAnchors(Path directory) {
        if (!Files.isDirectory(directory) || !Files.isWritable(directory)) {
            throw new IllegalArgumentException("agentic.audit.anchor-directory is not a directory where this process can write: "
                    + directory);
        }
        this.directory = directory;
    }

    /** The latest heads that were kept, by chain. Each file is written only after the one before it has fitted. */
    public Map<String, Head> latest() {
        List<Path> files;
        try (var all = Files.list(directory)) {
            files = all.filter(file -> file.getFileName().toString().startsWith(PREFIX)).sorted().toList();
            for (Path file : files.reversed()) {
                List<String> lines = Files.readAllLines(file);
                if (!lines.isEmpty() && END.equals(lines.getLast())) {
                    return heads(file, lines.subList(0, lines.size() - 1));
                }
                LOG.warnf("%s is not complete, so the file before it counts", file);
            }
        } catch (IOException unreadable) {
            throw new UncheckedIOException("the kept heads of the audit chains cannot be read", unreadable);
        }
        return Map.of();
    }

    private static Map<String, Head> heads(Path file, List<String> lines) {
        Map<String, Head> heads = new TreeMap<>();
        for (String line : lines) {
            String[] parts = line.split(" ");
            if (parts.length != 3 || !parts[0].matches("[1-9][0-9]{0,17}") || !parts[1].matches("[0-9a-f]{64}")) {
                throw new IllegalStateException("not a file with the heads of audit chains: " + file);
            }
            heads.put(parts[2], new Head(Long.parseLong(parts[0]), parts[1]));
        }
        return heads;
    }

    /** Writes a new file, and changes none that is there. */
    void keep(Map<String, Head> heads, Instant now) {
        List<String> lines = new ArrayList<>();
        new TreeMap<>(heads).forEach((chain, head) -> lines.add(head.sequence() + " " + head.hash() + " " + chain));
        lines.add(END);
        try {
            Files.write(directory.resolve(PREFIX + TIME.format(now) + ".txt"), lines, StandardOpenOption.CREATE_NEW);
        } catch (IOException failed) {
            throw new UncheckedIOException("the heads of the audit chains cannot be kept", failed);
        }
    }
}
