package ru.trafficmarkering.model.wallet;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.google.common.hash.Hashing;
import io.github.novacrypto.base58.Base58;
import org.bouncycastle.jcajce.provider.digest.Keccak;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/** Тарифы для новых выплат. В существующих переводах хранится сбор на момент подачи. */
public enum PayoutNetwork {
    TRC20("TRON (TRC-20)", 550L),
    BEP20("BNB Smart Chain (BEP-20)", 300L),
    TON("TON", 350L);

    private static final Pattern BSC_ADDRESS = Pattern.compile("0x[0-9a-fA-F]{40}");
    private static final Pattern TON_ADDRESS = Pattern.compile("(?:EQ|UQ)(?:[A-Za-z0-9_-]{46}|[A-Za-z0-9+/]{46})");

    private final String label;
    private final long networkFeeKopecks;

    PayoutNetwork(String label, long networkFeeKopecks) {
        this.label = label;
        this.networkFeeKopecks = networkFeeKopecks;
    }

    /** Запрещаем выбор сети по её порядковому номеру в enum. */
    @JsonCreator
    public static PayoutNetwork parse(String name) {
        return valueOf(name);
    }

    public String label() {
        return label;
    }

    public long networkFeeKopecks() {
        return networkFeeKopecks;
    }

    public boolean validAddress(String address) {
        return address != null && switch (this) {
            case TRC20 -> validTron(address);
            case BEP20 -> validBsc(address);
            case TON -> validTon(address);
        };
    }

    private static boolean validTron(String address) {
        if (!Transfer.isTronAddress(address)) {
            return false;
        }
        byte[] decoded = Base58.base58Decode(address);
        if (decoded.length != 25 || decoded[0] != 0x41 || isZero(decoded, 1, 21)) {
            return false;
        }
        byte[] first = Hashing.sha256().hashBytes(decoded, 0, 21).asBytes();
        byte[] checksum = Hashing.sha256().hashBytes(first).asBytes();
        return Arrays.equals(decoded, 21, 25, checksum, 0, 4);
    }

    private static boolean validBsc(String address) {
        if (!BSC_ADDRESS.matcher(address).matches()) {
            return false;
        }
        String hex = address.substring(2);
        if (hex.equals("0".repeat(40))) {
            return false;
        }
        // Для адресов в смешанном регистре проверяем EIP-55.
        String lower = hex.toLowerCase(Locale.ROOT);
        if (hex.equals(lower) || hex.equals(hex.toUpperCase(Locale.ROOT))) {
            return true;
        }
        byte[] digest = new Keccak.Digest256().digest(lower.getBytes(StandardCharsets.US_ASCII));
        String hash = HexFormat.of().formatHex(digest);
        for (int i = 0; i < hex.length(); i++) {
            char c = hex.charAt(i);
            if (Character.isLetter(c) && Character.isUpperCase(c) != (Character.digit(hash.charAt(i), 16) >= 8)) {
                return false;
            }
        }
        return true;
    }

    private static boolean validTon(String address) {
        if (!TON_ADDRESS.matcher(address).matches()) {
            return false;
        }
        // User-friendly, mainnet, workchain 0. EQ — bounceable, UQ — non-bounceable.
        byte[] bytes = Base64.getUrlDecoder().decode(address.replace('+', '-').replace('/', '_'));
        if (bytes[1] != 0 || isZero(bytes, 2, 34)) {
            return false;
        }
        // Последние два байта — CRC16-XMODEM первых 34 байт, старший байт первым.
        int crc = 0;
        for (int i = 0; i < 34; i++) {
            crc ^= Byte.toUnsignedInt(bytes[i]) << 8;
            for (int bit = 0; bit < 8; bit++) {
                crc = ((crc << 1) ^ ((crc & 0x8000) == 0 ? 0 : 0x1021)) & 0xffff;
            }
        }
        return bytes[34] == (byte) (crc >>> 8) && bytes[35] == (byte) crc;
    }

    private static boolean isZero(byte[] bytes, int from, int to) {
        for (int i = from; i < to; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }
}
