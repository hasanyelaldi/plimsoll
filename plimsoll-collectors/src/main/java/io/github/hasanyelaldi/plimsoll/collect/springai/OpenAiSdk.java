package io.github.hasanyelaldi.plimsoll.collect.springai;

import io.github.hasanyelaldi.plimsoll.collect.kb.DefaultsKb;
import io.github.hasanyelaldi.plimsoll.collect.spring.SpringProperties;
import io.github.hasanyelaldi.plimsoll.collect.spring.SpringProperties.Property;
import io.github.hasanyelaldi.plimsoll.model.Durations;
import io.github.hasanyelaldi.plimsoll.model.FailureClass;
import io.github.hasanyelaldi.plimsoll.model.Layer;
import io.github.hasanyelaldi.plimsoll.model.RetryConditions;
import io.github.hasanyelaldi.plimsoll.model.RetryPolicy;
import io.github.hasanyelaldi.plimsoll.model.Source;
import io.github.hasanyelaldi.plimsoll.model.Val;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * The retries of the OpenAI Java SDK client Spring AI builds for its OpenAI chat model from 2.0.0-M5 on (#108).
 *
 * <p>{@code max-retries} counts retries only, {@code timeout} bounds each try. Both are read from
 * {@code spring.ai.openai.chat}, then from {@code spring.ai.openai}, else Spring AI's defaults apply. Spring AI
 * cannot tell a chat {@code max-retries} that equals the default from one that is not set, so the common property wins
 * over it; up to 2.0.0 the same holds for {@code timeout}. The back-off and the retried errors are fixed in the SDK.
 */
final class OpenAiSdk {

    static final String KB = "spring-ai-openai";
    private static final String COMMON = "spring.ai.openai.";
    private static final String CHAT = "spring.ai.openai.chat.";
    /** Settings that look as if they applied but never reach the SDK client. */
    private static final List<String> IGNORED = List.of("spring.ai.retry.max-attempts",
            "spring.ai.retry.on-client-errors", "spring.ai.retry.on-http-codes",
            "spring.ai.retry.exclude-on-http-codes", "spring.ai.retry.backoff.initial-interval",
            "spring.ai.retry.backoff.multiplier", "spring.ai.retry.backoff.max-interval",
            CHAT + "options.max-retries", CHAT + "options.timeout");

    /** @param notes without the edge they are about */
    record Client(Layer layer, List<String> notes) {}

    private OpenAiSdk() {}

    static boolean covers(String version, DefaultsKb kb) {
        return listed(version, "sdk-versions", kb);
    }

    static String operation(DefaultsKb kb) {
        return "POST " + kb.lookup(KB, "completions-path").map(DefaultsKb.Entry::value).orElse("(chat completions)");
    }

    /** @param at the version and where it is declared, for the evidence */
    static Client client(SpringProperties props, DefaultsKb kb, String version, String at) {
        List<String> notes = new ArrayList<>();
        Val<Integer> retries = setting(props, kb, "max-retries", at, true, SpringAiCollector::integer);
        Val<Integer> total = retries.isKnown()
                ? new Val<>(retries.value() + 1, retries.source(), retries.evidence() + " (max-retries "
                        + retries.value() + " + 1: it counts retries only)")
                : retries;

        Val<Duration> perTry;
        if (listed(version, "timeout-ignored-versions", kb)) {
            DefaultsKb.Entry why = kb.lookup(KB, "timeout-ignored-versions").orElseThrow();
            perTry = kb.defaultOr(KB, "timeout", OpenAiSdk::timeout,
                    at + " always sends its default timeout (" + why.evidence() + ")");
            for (String name : List.of(CHAT + "timeout", COMMON + "timeout")) {
                get(props, name).ifPresent(p -> notes.add(p.evidence() + ": " + name + " does not apply: " + at
                        + " always sends its default timeout with the request (" + why.evidence() + ")"));
            }
        } else {
            perTry = setting(props, kb, "timeout", at, listed(version, "timeout-default-is-unset-versions", kb),
                    OpenAiSdk::timeout);
        }

        String fixed = "fixed in the OpenAI Java SDK";
        Val<Set<String>> on = new Val<>(Collections.unmodifiableSet(new TreeSet<>(
                List.of("408", "409", "429", "5xx", "OpenAIIoException"))), Source.LIBRARY_DEFAULT,
                "the OpenAI Java SDK retries I/O errors, 408, 409, 429 and 5xx");
        RetryPolicy policy = new RetryPolicy(total, perTry,
                kb.defaultOr(KB, "backoff.initial", SpringAiCollector::duration, fixed),
                kb.defaultOr(KB, "backoff.multiplier", Double::valueOf, fixed),
                kb.defaultOr(KB, "backoff.max", SpringAiCollector::duration, fixed),
                kb.defaultOr(KB, "jitter", Boolean::valueOf, fixed), on);
        RetryConditions conditions = new RetryConditions(kb.retried(KB, on, c -> c.matches("\\d{3}")
                ? FailureClass.status(Integer.parseInt(c)).map(Set::of).orElse(Set.of()) : null), kb.givesUpAs(KB));
        Layer layer = new Layer(SpringAiCollector.KIND, policy, kb.defaultOr(KB, "overall-timeout",
                OpenAiSdk::timeout, "the SDK bounds each try only"), conditions);

        for (String name : IGNORED) {
            get(props, name).ifPresent(p -> notes.add(p.evidence() + ": " + name + " does not apply to the OpenAI chat "
                    + "model of " + at + "; its retries and timeout come from " + CHAT + "{max-retries,timeout} and "
                    + COMMON + "{max-retries,timeout}"));
        }
        notes.add(at + ": the OpenAI Java SDK retries the request, for call() and stream(); a Retry-After header of "
                + "the response replaces the back-off, and tool calls run after each response, each tool round being "
                + "another model call (" + kb.lookup(KB, "sdk-versions").orElseThrow().evidence() + ")");
        return new Client(layer, List.copyOf(notes));
    }

    /**
     * The chat property, else the common one, else the default.
     *
     * @param defaultIsUnset whether a chat value that equals the default gives way to the common property
     */
    private static <T> Val<T> setting(SpringProperties props, DefaultsKb kb, String key, String at,
            boolean defaultIsUnset, Function<String, T> parse) {
        Val<T> standard = kb.defaultOr(KB, key, parse, key + " not set in spring.ai.openai.chat or spring.ai.openai; "
                + at);
        Optional<Property> chat = get(props, CHAT + key);
        Optional<Property> common = get(props, COMMON + key);
        if (chat.isEmpty()) {
            return common.map(p -> explicit(p, COMMON + key, parse)).orElse(standard);
        }
        Val<T> own = explicit(chat.get(), CHAT + key, parse);
        if (!defaultIsUnset || common.isEmpty()) {
            return own;
        }
        if (!own.isKnown()) {
            return own;
        }
        if (!own.value().equals(standard.value())) {
            return own;
        }
        Val<T> shared = explicit(common.get(), COMMON + key, parse);
        String why = " (" + CHAT + key + " at " + own.evidence() + " equals the default, so Spring AI takes "
                + COMMON + key + ")";
        return new Val<>(shared.value(), shared.source(), shared.evidence() + why);
    }

    private static <T> Val<T> explicit(Property p, String name, Function<String, T> parse) {
        return p.isPlaceholder() ? Val.unknown(p.evidence() + ": " + name + " is a placeholder (" + p.text() + ")")
                : Val.explicit(parse.apply(p.text()), p.evidence());
    }

    /** Zero means no timeout to the SDK. */
    private static Duration timeout(String text) {
        if (text.strip().equals("unlimited")) {
            return Durations.UNLIMITED;
        }
        Duration d = SpringAiCollector.duration(text);
        return d.isZero() ? Durations.UNLIMITED : d;
    }

    private static Optional<Property> get(SpringProperties props, String name) {
        return props.get(name.split("\\."));
    }

    private static boolean listed(String version, String parameter, DefaultsKb kb) {
        return kb.lookup(KB, parameter).filter(e -> List.of(e.value().split(",")).contains(version)).isPresent();
    }
}
