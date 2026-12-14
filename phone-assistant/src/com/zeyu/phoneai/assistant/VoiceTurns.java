package com.zeyu.phoneai.assistant;

import java.util.HashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** One right-hand row per recording, even when relay and HTTP delivery race. UI thread only. */
final class VoiceTurns<T> {
    // A late status or an older waiting notice must never replace recognized words.
    enum Source { STATUS, SAVED, WAITING, PROGRESS, TERMINAL, FINAL }

    private static final class Turn<T> {
        final T row;
        T lastReply;
        Source source;
        String text;

        Turn(T row, Source source, String text) {
            this.row = row;
            this.source = source;
            this.text = text;
        }
    }

    private final Map<String, Turn<T>> turns = new HashMap<>();
    private final Function<String, T> insert;
    private final BiConsumer<T, String> replace;

    VoiceTurns(Function<String, T> insert, BiConsumer<T, String> replace) {
        this.insert = insert;
        this.replace = replace;
    }

    boolean update(String session, String rawText, Source source) {
        if (session == null || session.isEmpty() || session.startsWith("img-")) return false;
        String text = rawText == null ? "" : rawText.trim();
        if (text.isEmpty()) return false;
        Turn<T> turn = turns.get(session);
        if (turn == null) {
            T row = insert.apply(text);
            if (row == null) return false;
            turns.put(session, new Turn<>(row, source, text));
            return true;
        }
        if (source.compareTo(turn.source) < 0) return false;
        turn.source = source;
        if (text.equals(turn.text)) return false;
        turn.text = text;
        replace.accept(turn.row, text);
        return true;
    }

    String transcript(String session) {
        Turn<T> turn = turns.get(session);
        return turn == null || turn.source == Source.STATUS ? "" : turn.text;
    }

    /** Return the preceding row in this turn, even if a newer turn has started. */
    T anchorReply(String session, T reply) {
        Turn<T> turn = turns.get(session);
        if (turn == null || reply == null) return null;
        T previous = turn.lastReply == null ? turn.row : turn.lastReply;
        turn.lastReply = reply;
        return previous;
    }
}
