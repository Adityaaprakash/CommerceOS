package com.commerceos.tenancy.internal.dns;

import com.commerceos.tenancy.application.DnsTxtResolverPort;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Objects;
import javax.naming.CommunicationException;
import javax.naming.Context;
import javax.naming.NameNotFoundException;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.ServiceUnavailableException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.InitialDirContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Pure-Java JNDI DNS TXT resolver enforcing bounded timeouts, record-count caps, value-length
 * caps, RFC 1035 multi-chunk TXT string concatenation, and safe error classification with zero
 * shell invocation and zero raw untrusted DNS logging.
 */
@Component
public class JndiDnsTxtResolverAdapter implements DnsTxtResolverPort {

    static final int MAX_RECORDS = 32;
    static final int MAX_VALUE_LENGTH = 512;
    private static final String INITIAL_TIMEOUT_MS = "2000";
    private static final String RETRIES = "1";
    private static final Logger log = LoggerFactory.getLogger(JndiDnsTxtResolverAdapter.class);

    @Override
    public DnsTxtLookupResult lookupTxtRecords(String recordName) {
        Objects.requireNonNull(recordName, "recordName must not be null");
        String cleanName = recordName.trim();
        if (cleanName.isEmpty() || cleanName.length() > 253) {
            return DnsTxtLookupResult.ofStatus(cleanName, DnsLookupStatus.NOT_FOUND);
        }

        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.dns.DnsContextFactory");
        env.put("com.sun.jndi.dns.timeout.initial", INITIAL_TIMEOUT_MS);
        env.put("com.sun.jndi.dns.timeout.retries", RETRIES);

        InitialDirContext ctx = null;
        try {
            ctx = new InitialDirContext(env);
            Attributes attrs = ctx.getAttributes(cleanName, new String[] {"TXT"});
            Attribute txtAttr = attrs.get("TXT");
            if (txtAttr == null || txtAttr.size() == 0) {
                return DnsTxtLookupResult.ofStatus(cleanName, DnsLookupStatus.NOT_FOUND);
            }
            List<String> values = extractBoundedTxtValues(txtAttr);
            if (values.isEmpty()) {
                return DnsTxtLookupResult.ofStatus(cleanName, DnsLookupStatus.NOT_FOUND);
            }
            return DnsTxtLookupResult.found(cleanName, values);
        } catch (NameNotFoundException ex) {
            return DnsTxtLookupResult.ofStatus(cleanName, DnsLookupStatus.NOT_FOUND);
        } catch (ServiceUnavailableException ex) {
            return classifyFailure(cleanName, ex, DnsLookupStatus.SERVFAIL);
        } catch (CommunicationException ex) {
            return classifyFailure(cleanName, ex, DnsLookupStatus.UNAVAILABLE);
        } catch (NamingException ex) {
            return classifyFailure(cleanName, ex, DnsLookupStatus.UNAVAILABLE);
        } finally {
            closeQuietly(ctx);
        }
    }

    private static DnsTxtLookupResult classifyFailure(
            String cleanName, NamingException ex, DnsLookupStatus fallbackStatus) {
        if (hasTimeoutCause(ex)) {
            log.warn("DNS TXT lookup timed out for challenge record.");
            return DnsTxtLookupResult.ofStatus(cleanName, DnsLookupStatus.TIMEOUT);
        }
        log.warn(
                "DNS TXT lookup failed [status={}, exception={}]",
                fallbackStatus,
                ex.getClass().getSimpleName());
        return DnsTxtLookupResult.ofStatus(cleanName, fallbackStatus);
    }

    private static boolean hasTimeoutCause(Throwable ex) {
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth < 6) {
            if (cur instanceof SocketTimeoutException) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null && msg.toLowerCase(java.util.Locale.ROOT).contains("timed out")) {
                return true;
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    private static List<String> extractBoundedTxtValues(Attribute txtAttr) throws NamingException {
        List<String> values = new ArrayList<>();
        NamingEnumeration<?> all = txtAttr.getAll();
        try {
            while (all.hasMore() && values.size() < MAX_RECORDS) {
                Object item = all.next();
                if (item != null) {
                    String parsed = parseTxtRecordAttribute(item.toString());
                    if (parsed != null && !parsed.isEmpty() && parsed.length() <= MAX_VALUE_LENGTH) {
                        values.add(parsed);
                    }
                }
            }
        } finally {
            all.close();
        }
        return values;
    }

    /**
     * Parses a JNDI RFC 1035 TXT record string, concatenating multiple quoted character-strings
     * inside one TXT RR (e.g., {@code "part1" "part2"} &rarr; {@code part1part2}) and unescaping
     * {@code \"} and {@code \\}. Rejects oversized values cleanly by returning {@code null}.
     */
    public static String parseTxtRecordAttribute(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.indexOf('"') < 0) {
            return trimmed.length() <= MAX_VALUE_LENGTH ? trimmed : null;
        }
        return decodeQuotedTxt(trimmed);
    }

    private static String decodeQuotedTxt(String trimmed) {
        StringBuilder out = new StringBuilder(Math.min(trimmed.length(), MAX_VALUE_LENGTH));
        boolean inQuotes = false;
        boolean escaped = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (escaped) {
                out.append(ch);
                escaped = false;
            } else if (ch == '\\' && inQuotes) {
                escaped = true;
            } else if (ch == '"') {
                inQuotes = !inQuotes;
            } else if (inQuotes || !Character.isWhitespace(ch)) {
                out.append(ch);
            }
            if (out.length() > MAX_VALUE_LENGTH) {
                return null;
            }
        }
        return out.toString();
    }

    private static void closeQuietly(InitialDirContext ctx) {
        if (ctx != null) {
            try {
                ctx.close();
            } catch (NamingException ignored) {
                // Closing best-effort JNDI DNS context.
            }
        }
    }
}
