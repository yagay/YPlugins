package com.yagay.yplugins.ynfc;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

/** NFC-A JSON profile encoding ported from YSuite NfcProfileFile. */
public final class NfcProfile {
    public static final int MAX_BYTES = 4096;

    private NfcProfile() {}

    public static NfcCard decode(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Empty profile");
        if (raw.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IllegalArgumentException("Profile exceeds 4096 bytes");
        try {
            JSONObject object = new JSONObject(raw);
            String type = object.optString("type", "NFC_A");
            if (!type.isEmpty() && !"NFC_A".equalsIgnoreCase(type)) throw new IllegalArgumentException("Unsupported profile type");
            return new NfcCard(object.optString("name", "NFC-A"), object.optString("uid", ""),
                    object.optString("sak", NfcCard.DEFAULT_SAK), object.optString("atqa", NfcCard.DEFAULT_ATQA));
        } catch (org.json.JSONException error) {
            throw new IllegalArgumentException("Invalid profile JSON");
        }
    }

    public static String encode(NfcCard card) {
        if (card == null) throw new IllegalArgumentException("Missing card");
        try {
            JSONObject object = new JSONObject();
            object.put("type", "NFC_A");
            object.put("name", card.name());
            object.put("uid", card.uid());
            object.put("atqa", card.atqa());
            object.put("sak", card.sak());
            String text = object.toString(2);
            if (text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES)
                throw new IllegalArgumentException("Profile exceeds 4096 bytes");
            return text;
        } catch (Exception error) {
            throw new IllegalArgumentException("Could not encode NFC-A profile");
        }
    }
}
