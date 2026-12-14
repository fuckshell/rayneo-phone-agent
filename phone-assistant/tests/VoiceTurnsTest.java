package com.zeyu.phoneai.assistant;

import java.util.ArrayList;
import java.util.List;

import static com.zeyu.phoneai.assistant.VoiceTurns.Source.*;

public final class VoiceTurnsTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        List<String> rows = new ArrayList<>();
        VoiceTurns<Integer> turns = new VoiceTurns<>(text -> {
            rows.add(text);
            return rows.size() - 1;
        }, rows::set);

        turns.update("a", "正在聆听", STATUS);
        turns.update("a", "正在转写", STATUS);
        check(turns.transcript("a").isEmpty(), "a placeholder is not a transcript");
        turns.update("b", "正在聆听", STATUS);
        turns.update("b", "第二句", FINAL);
        turns.update("a", "  第一句  ", PROGRESS);
        check(!turns.update("a", "第一句", PROGRESS), "duplicate polling should not scroll");
        turns.update("a", "等待取回", STATUS);
        turns.update("a", "旧转写", WAITING);
        turns.update("a", " ", FINAL);
        check(rows.get(0).equals("第一句"), "late placeholder replaced recognized speech");
        turns.update("a", "第一句修订", TERMINAL);
        turns.update("a", "第一句定稿", FINAL);
        turns.update("a", "旧通知", TERMINAL);
        check(rows.size() == 2 && rows.get(0).equals("第一句定稿") && rows.get(1).equals("第二句"),
                "out-of-order replies lost or reordered a row");

        turns.update("c", "取回的原话", SAVED);
        turns.update("c", "重新查询", STATUS);
        turns.update("c", null, FINAL);
        check(rows.get(2).equals("取回的原话"), "resume lost prior progress");
        turns.update("d", "语音未能转写", STATUS);
        turns.update("d", "迟到的原话", TERMINAL);
        check(!turns.update("d", "迟到的原话", FINAL), "same words should not redraw");
        turns.update("d", "过期的通知", TERMINAL);
        check(rows.get(3).equals("迟到的原话"), "late transcript did not stick");
        turns.update("img-photo", "图片", TERMINAL);
        turns.update("", "缺少编号", TERMINAL);
        check(rows.size() == 4, "unrelated notices created voice rows");
        check(turns.anchorReply("b", 4) == 1, "new turn anchored to the wrong recording");
        check(turns.anchorReply("a", 5) == 0, "delayed progress followed a newer turn");
        check(turns.anchorReply("a", 6) == 5, "completion displaced the waiting message");
        check(turns.anchorReply("img-photo", 7) == null, "image reply joined a voice turn");
        System.out.println("Voice turns: capture, overlapping replies, duplicate delivery, resume, late ASR passed");
    }
}
