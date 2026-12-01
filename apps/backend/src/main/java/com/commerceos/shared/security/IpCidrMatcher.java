package com.commerceos.shared.security;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Validates and matches IPv4/IPv6 CIDR blocks strictly on numeric IP literals without DNS lookups.
 */
public final class IpCidrMatcher {

    private static final Pattern IP_LITERAL_HINT = Pattern.compile("^[0-9a-fA-F:.]+$");

    private final List<CidrBlock> blocks;

    private IpCidrMatcher(List<CidrBlock> blocks) {
        this.blocks = blocks;
    }

    public static IpCidrMatcher parse(List<String> cidrs) {
        if (cidrs == null || cidrs.isEmpty()) {
            return new IpCidrMatcher(List.of());
        }
        List<CidrBlock> parsed = new ArrayList<>(cidrs.size());
        for (String raw : cidrs) {
            if (raw != null && !raw.isBlank()) {
                parsed.add(CidrBlock.parse(raw.trim()));
            }
        }
        return new IpCidrMatcher(List.copyOf(parsed));
    }

    public boolean isEmpty() {
        return blocks.isEmpty();
    }

    public boolean matches(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank() || blocks.isEmpty()) {
            return false;
        }
        String candidate = stripZoneIndex(remoteAddr.trim());
        if (!IP_LITERAL_HINT.matcher(candidate).matches()) {
            return false;
        }
        InetAddress addr = parseNumericAddress(candidate);
        if (addr == null) {
            return false;
        }
        for (CidrBlock block : blocks) {
            if (block.matches(addr)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isValidIpLiteral(String rawIp) {
        if (rawIp == null || rawIp.isBlank()) {
            return false;
        }
        String candidate = stripZoneIndex(rawIp.trim());
        return IP_LITERAL_HINT.matcher(candidate).matches() && parseNumericAddress(candidate) != null;
    }

    private static String stripZoneIndex(String candidate) {
        int zoneIdx = candidate.indexOf('%');
        return zoneIdx == -1 ? candidate : candidate.substring(0, zoneIdx);
    }

    private static InetAddress parseNumericAddress(String rawIp) {
        try {
            return InetAddress.getByAddress(rawIp, InetAddress.getByName(rawIp).getAddress());
        } catch (UnknownHostException ex) {
            return null;
        }
    }

    public static void validateCidrsOrThrow(List<String> cidrs) {
        try {
            parse(cidrs);
        } catch (IllegalStateException ex) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, ex.getMessage());
        }
    }

    private record CidrBlock(byte[] networkBytes, int prefixLength) {

        static CidrBlock parse(String rawCidr) {
            String[] parts = rawCidr.split("/", -1);
            if (parts.length > 2
                    || parts[0].isBlank()
                    || !IP_LITERAL_HINT.matcher(parts[0]).matches()) {
                throw new IllegalStateException("Invalid CIDR configuration: " + rawCidr);
            }
            InetAddress address = parseNumericAddress(parts[0]);
            if (address == null) {
                throw new IllegalStateException("Unparseable IP address in CIDR: " + rawCidr);
            }
            byte[] addrBytes = address.getAddress();
            int maxBits = addrBytes.length * 8;
            int prefix = parts.length == 2 ? parsePrefix(parts[1], maxBits) : maxBits;
            return new CidrBlock(addrBytes, prefix);
        }

        private static int parsePrefix(String rawPrefix, int maxBits) {
            try {
                int prefix = Integer.parseInt(rawPrefix);
                if (prefix < 0 || prefix > maxBits) {
                    throw new IllegalStateException("CIDR prefix out of bounds: " + rawPrefix);
                }
                return prefix;
            } catch (NumberFormatException ex) {
                throw new IllegalStateException("Invalid CIDR prefix: " + rawPrefix, ex);
            }
        }

        boolean matches(InetAddress candidate) {
            byte[] candBytes = candidate.getAddress();
            if (candBytes.length != networkBytes.length) {
                return false;
            }
            int bits = networkBytes.length * 8;
            if (prefixLength == 0) {
                return true;
            }
            BigInteger netInt = new BigInteger(1, networkBytes);
            BigInteger candInt = new BigInteger(1, candBytes);
            int shift = bits - prefixLength;
            return netInt.shiftRight(shift).equals(candInt.shiftRight(shift));
        }
    }
}
