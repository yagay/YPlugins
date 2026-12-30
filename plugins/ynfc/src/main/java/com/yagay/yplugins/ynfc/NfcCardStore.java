package com.yagay.yplugins.ynfc;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Bounded JSON persistence for saved NFC-A cards inside YConfigStore. */
public final class NfcCardStore {
    public static final int MAX_CARDS = 64;
    public static final int MAX_RAW = 24 * 1024;

    private NfcCardStore() {}

    public static List<NfcCard> parse(String raw) {
        List<NfcCard> cards = new ArrayList<>();
        if (raw == null || raw.isBlank() || raw.length() > MAX_RAW) return cards;
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length() && cards.size() < MAX_CARDS; i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                try {
                    NfcCard card = new NfcCard(item.optString("name", ""), item.optString("uid", ""),
                            item.optString("sak", NfcCard.DEFAULT_SAK), item.optString("atqa", NfcCard.DEFAULT_ATQA));
                    if (find(cards, card.uid()) == null) cards.add(card);
                } catch (IllegalArgumentException ignored) {
                    // Ignore malformed entries; the rest of the saved cards stay usable.
                }
            }
        } catch (Exception ignored) {
            return new ArrayList<>();
        }
        return cards;
    }

    public static String serialize(List<NfcCard> cards) {
        JSONArray array = new JSONArray();
        int count = 0;
        for (NfcCard card : cards) {
            if (count++ >= MAX_CARDS) break;
            try {
                array.put(new JSONObject().put("name", card.name()).put("uid", card.uid())
                        .put("sak", card.sak()).put("atqa", card.atqa()));
            } catch (Exception ignored) {}
        }
        String out = array.toString();
        return out.length() > MAX_RAW ? "[]" : out;
    }

    public static NfcCard find(List<NfcCard> cards, String uid) {
        if (uid == null) return null;
        for (NfcCard card : cards) if (card.uid().equalsIgnoreCase(uid.trim())) return card;
        return null;
    }

    public static List<NfcCard> upsert(List<NfcCard> cards, NfcCard incoming) {
        List<NfcCard> result = new ArrayList<>();
        boolean replaced = false;
        for (NfcCard card : cards) {
            if (card.uid().equalsIgnoreCase(incoming.uid())) {
                if (!replaced) result.add(incoming);
                replaced = true;
            } else {
                result.add(card);
            }
        }
        if (!replaced) result.add(incoming);
        while (result.size() > MAX_CARDS) result.remove(0);
        return result;
    }

    public static List<NfcCard> remove(List<NfcCard> cards, String uid) {
        List<NfcCard> result = new ArrayList<>();
        for (NfcCard card : cards) if (!card.uid().equalsIgnoreCase(uid)) result.add(card);
        return result;
    }
}
