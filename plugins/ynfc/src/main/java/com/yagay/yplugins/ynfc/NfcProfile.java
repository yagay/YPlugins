package com.yagay.yplugins.ynfc;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

/** NFC-A JSON profile encoding ported from YSuite NfcProfileFile. */
public final class NfcProfile {
    public static final int MAX_BYTES = 4096;

    private NfcProfile() {}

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
