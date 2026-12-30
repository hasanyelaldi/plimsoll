package io.github.hasanyelaldi.plimsoll.collect.detect;

import io.github.hasanyelaldi.plimsoll.io.YamlTree;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.Entry;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.ListNode;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.MapNode;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.Node;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.Scalar;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Matches the patterns for files that configure a proxy or a mesh rather than one service (#42): Kubernetes objects,
 * NGINX configuration and Kong declarative configuration. A setting that switches the mechanism off is no match.
 */
final class DeploymentFiles {

    /** The block with two or more servers, which NGINX tries in turn by default. */
    static final String NGINX_UPSTREAM = "upstream";

    private static final Pattern NGINX_NAME = Pattern.compile(".*\\.conf(\\.template)?");
    private static final Pattern NGINX_TEXT =
            Pattern.compile("(?m)^\\s*(proxy_(pass|next_upstream\\w*|read_timeout)\\s|upstream\\s+\\S+\\s*\\{)");
    private static final Pattern KONG_TEXT = Pattern.compile("(?m)^[\"']?_format_version[\"']?\\s*:");
    /** Scalars that leave a retry, timeout or breaker field without effect. */
    private static final Set<String> OFF = Set.of("", "0", "false", "null", "~");

    private DeploymentFiles() {}

    static boolean isNginx(String fileName, String text) {
        return NGINX_NAME.matcher(fileName).matches() && NGINX_TEXT.matcher(text).find();
    }

    static boolean isKong(String fileName, String text) {
        return fileName.matches(".*\\.ya?ml") && KONG_TEXT.matcher(text).find();
    }

    // --- YAML

    /**
     * The line of the first field {@code pattern} ({@code <group>/<Kind>#<field path>}) sets in {@code doc}, or in an
     * item of a {@code List}.
     */
    static Optional<Integer> kubernetesMatch(Node doc, String pattern) {
        int slash = pattern.indexOf('/');
        int hash = pattern.indexOf('#');
        String group = pattern.substring(0, slash);
        String kind = pattern.substring(slash + 1, hash);
        if (!(doc instanceof MapNode m)) {
            return Optional.empty();
        }
        if (text(m, "kind").equals("List") && m.entries().get("items") instanceof Entry e
                && e.value() instanceof ListNode items) {
            return items.items().stream().flatMap(i -> kubernetesMatch(i, pattern).stream()).findFirst();
        }
        return text(m, "kind").equals(kind) && text(m, "apiVersion").startsWith(group + "/")
                ? field(m, pattern.substring(hash + 1).split("\\."), 0, false) : Optional.empty();
    }

    /** As a field path; a trailing {@code ?} also matches an object without the last field, whose default applies. */
    static Optional<Integer> kongMatch(Node doc, String pattern) {
        boolean absent = pattern.endsWith("?");
        String path = absent ? pattern.substring(0, pattern.length() - 1) : pattern;
        return field(doc, path.split("\\."), 0, absent);
    }

    /** Lists on the way are searched item by item. */
    private static Optional<Integer> field(Node n, String[] path, int at, boolean absentMatches) {
        if (n instanceof ListNode list) {
            return list.items().stream().flatMap(i -> field(i, path, at, absentMatches).stream()).findFirst();
        }
        if (!(n instanceof MapNode m)) {
            return Optional.empty();
        }
        Entry e = m.entries().get(path[at]);
        if (at < path.length - 1) {
            return e == null ? Optional.empty() : field(e.value(), path, at + 1, absentMatches);
        }
        if (e == null) {
            return absentMatches ? Optional.of(m.line()) : Optional.empty();
        }
        return isSet(e.value()) ? Optional.of(e.keyLine()) : Optional.empty();
    }

    private static boolean isSet(Node n) {
        return switch (n) {
            case Scalar s -> s.text() != null && !OFF.contains(s.text());
            case MapNode m -> !m.entries().isEmpty();
            case ListNode l -> !l.items().isEmpty();
        };
    }

    private static String text(MapNode m, String key) {
        return m.entries().get(key) instanceof Entry e && e.value() instanceof Scalar s && s.text() != null
                ? s.text() : "";
    }

    // --- NGINX

    /**
     * One directive.
     *
     * @param blocks the names of the blocks around it, outermost first
     * @param block a number of its own for the innermost block; 0 outside every block
     * @param opens the number of the block it opens, or 0
     */
    record Directive(List<String> words, List<String> blocks, int block, int opens, int line) {

        String name() {
            return words.get(0);
        }
    }

    /** Lenient: a file that ends inside a block or a quote gives the directives read so far. */
    static List<Directive> nginx(String text) {
        List<Directive> out = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<Integer> open = new ArrayList<>(List.of(0));
        List<String> words = new ArrayList<>();
        int blocks = 0;
        int line = 1;
        int start = 1;
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\n') {
                line++;
                i++;
            } else if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '#') {
                while (i < text.length() && text.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == ';' || c == '{') {
                int opens = c == '{' ? ++blocks : 0;
                if (!words.isEmpty()) {
                    out.add(new Directive(List.copyOf(words), List.copyOf(names), open.get(open.size() - 1), opens,
                            start));
                }
                if (opens > 0) {
                    names.add(words.isEmpty() ? "" : words.get(0));
                    open.add(opens);
                }
                words.clear();
                i++;
            } else if (c == '}') {
                words.clear();
                if (!names.isEmpty()) {
                    names.remove(names.size() - 1);
                    open.remove(open.size() - 1);
                }
                i++;
            } else {
                if (words.isEmpty()) {
                    start = line;
                }
                StringBuilder word = new StringBuilder();
                char quote = c == '"' || c == '\'' ? c : 0;
                if (quote != 0) {
                    i++;
                }
                while (i < text.length()) {
                    char w = text.charAt(i);
                    if (quote != 0 ? w == quote : Character.isWhitespace(w) || w == ';' || w == '{' && !word.toString()
                            .endsWith("$")) {
                        break;
                    }
                    if (w == '\n') {
                        line++;
                    }
                    if (w == '\\' && i + 1 < text.length()) {
                        word.append(w);
                        w = text.charAt(++i);
                    }
                    word.append(w);
                    i++;
                    if (w == '{' && word.toString().endsWith("${")) {
                        while (i < text.length() && text.charAt(i) != '}' && text.charAt(i) != '\n') {
                            word.append(text.charAt(i++));
                        }
                    }
                }
                if (quote != 0) {
                    i++;
                }
                words.add(word.toString());
            }
        }
        return out;
    }

    /** {@code upstream} is a block with two or more servers in use; any other pattern is a directive. */
    static Optional<Integer> nginxMatch(List<Directive> directives, String pattern) {
        if (!pattern.equals(NGINX_UPSTREAM)) {
            return directives.stream().filter(d -> d.name().equals(pattern) && !oneTry(d)).map(Directive::line)
                    .findFirst();
        }
        // off for the whole file: an inner block that switches it on again is a match of its own directive
        if (directives.stream().anyMatch(d -> oneTry(d) && Set.of("", "http", "stream")
                .contains(String.join("/", d.blocks())))) {
            return Optional.empty();
        }
        return directives.stream().filter(d -> d.name().equals(NGINX_UPSTREAM) && d.opens() > 0)
                .filter(u -> directives.stream().filter(d -> d.block() == u.opens() && d.name().equals("server")
                        && !d.words().contains("down")).count() > 1)
                .map(Directive::line).findFirst();
    }

    /** {@code proxy_next_upstream off} and {@code proxy_next_upstream_tries 1} leave one try. */
    private static boolean oneTry(Directive d) {
        return d.name().equals("proxy_next_upstream") && d.words().contains("off")
                || d.name().equals("proxy_next_upstream_tries") && d.words().size() > 1 && d.words().get(1).equals("1");
    }
}
