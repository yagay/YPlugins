package com.yagay.yplugins.ynfc;

import java.util.Locale;
import java.util.Objects;

/** Saved NFC-A card metadata ported from YSuite YNFC CardModel/NfcProfileFile. */
public final class NfcCard {
    public static final String DEFAULT_SAK = "08";
    public static final String DEFAULT_ATQA = "0400";

    private final String name;
    private final String uid;
    private final String sak;
    private final String atqa;

    public NfcCard(String name, String uid, String sak, String atqa) {
        this.name = normalizeName(name);
        this.uid = normalizedHex(uid, 4, 7, 10);
        this.sak = normalizedHex(sak == null || sak.isBlank() ? DEFAULT_SAK : sak, 1);
        this.atqa = normalizedHex(atqa == null || atqa.isBlank() ? DEFAULT_ATQA : atqa, 2);
    }

    public String name() { return name; }
    public String uid() { return uid; }
    public String sak() { return sak; }
    public String atqa() { return atqa; }

    public NfcCard withName(String value) { return new NfcCard(value, uid, sak, atqa); }

    public static String normalizeUid(String raw) {
        return normalizedHex(raw, 4, 7, 10);
    }

    public static String normalizeName(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) value = "NFC-A";
        if (value.length() > 48 || value.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Card name must be 1-48 characters");
        return value;
    }

    public static String normalizedHex(String value, int... sizes) {
        if (value == null) throw new IllegalArgumentException("Missing hex field");
        String hex = value.replaceAll("[\\s:.-]", "").toUpperCase(Locale.ROOT);
        if (hex.isEmpty() || !hex.matches("[0-9A-F]+"))
            throw new IllegalArgumentException("Invalid NFC-A hex field");
        for (int bytes : sizes) if (bytes * 2 == hex.length()) return hex;
        StringBuilder expected = new StringBuilder();
        for (int bytes : sizes) {
            if (expected.length() > 0) expected.append('/');
            expected.append(bytes);
        }
        throw new IllegalArgumentException("Expected " + expected + " bytes");
    }

    public static String uidType(String uid) {
        return switch (uid.length()) {
            case 8 -> "4-byte standard";
            case 14 -> "7-byte Ultralight";
            case 20 -> "10-byte extended";
            default -> "unknown";
        };
    }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof NfcCard card)) return false;
        return name.equals(card.name) && uid.equals(card.uid) && sak.equals(card.sak) && atqa.equals(card.atqa);
    }

    @Override public int hashCode() { return Objects.hash(name, uid, sak, atqa); }

    @Override public String toString() {
        return name + " · " + uid + " · SAK " + sak + " · ATQA " + atqa;
    }
}
