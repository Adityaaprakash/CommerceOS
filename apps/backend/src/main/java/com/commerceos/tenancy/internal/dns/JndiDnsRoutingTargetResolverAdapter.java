package com.commerceos.tenancy.internal.dns;

import com.commerceos.tenancy.application.DnsRoutingTargetResolverPort;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Locale;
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
 * Pure-Java JNDI DNS resolver for {@code CNAME}, {@code A}, and {@code AAAA} routing targets with
 * bounded timeouts, bounded record counts, zero shell execution, zero outbound HTTP, and zero raw
 * untrusted DNS logging.
 */
@Component
public class JndiDnsRoutingTargetResolverAdapter implements DnsRoutingTargetResolverPort {

    static final int MAX_RECORDS_PER_TYPE = 16;
    private static final String INITIAL_TIMEOUT_MS = "2000";
    private static final String RETRIES = "1";
    private static final Logger log = LoggerFactory.getLogger(JndiDnsRoutingTargetResolverAdapter.class);

    @Override
    public DnsRoutingRecords lookupRoutingRecords(String normalizedHost) {
        Objects.requireNonNull(normalizedHost, "normalizedHost must not be null");
        String cleanHost = normalizedHost.trim().toLowerCase(Locale.ROOT);
        if (cleanHost.isEmpty() || cleanHost.length() > 253) {
            return DnsRoutingRecords.ofStatus(cleanHost, RoutingLookupStatus.NOT_FOUND);
        }

        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.dns.DnsContextFactory");
        env.put("com.sun.jndi.dns.timeout.initial", INITIAL_TIMEOUT_MS);
        env.put("com.sun.jndi.dns.timeout.retries", RETRIES);

        InitialDirContext ctx = null;
        try {
            ctx = new InitialDirContext(env);
            Attributes attrs = ctx.getAttributes(cleanHost, new String[] {"CNAME", "A", "AAAA"});
            List<String> cnames = extractBoundedValues(attrs.get("CNAME"), true);
            List<String> ipv4 = extractBoundedValues(attrs.get("A"), false);
            List<String> ipv6 = extractBoundedValues(attrs.get("AAAA"), false);
            if (cnames.isEmpty() && ipv4.isEmpty() && ipv6.isEmpty()) {
                return DnsRoutingRecords.ofStatus(cleanHost, RoutingLookupStatus.NOT_FOUND);
            }
            return new DnsRoutingRecords(cleanHost, RoutingLookupStatus.FOUND, cnames, ipv4, ipv6);
        } catch (NameNotFoundException ex) {
            return DnsRoutingRecords.ofStatus(cleanHost, RoutingLookupStatus.NOT_FOUND);
        } catch (ServiceUnavailableException ex) {
            return classifyFailure(cleanHost, ex, RoutingLookupStatus.SERVFAIL);
        } catch (CommunicationException ex) {
            return classifyFailure(cleanHost, ex, RoutingLookupStatus.UNAVAILABLE);
        } catch (NamingException ex) {
            return classifyFailure(cleanHost, ex, RoutingLookupStatus.UNAVAILABLE);
        } finally {
            closeQuietly(ctx);
        }
    }

    private static DnsRoutingRecords classifyFailure(
            String host, NamingException ex, RoutingLookupStatus fallbackStatus) {
        if (hasTimeoutCause(ex)) {
            log.warn("DNS routing-target lookup timed out.");
            return DnsRoutingRecords.ofStatus(host, RoutingLookupStatus.TIMEOUT);
        }
        log.warn(
                "DNS routing-target lookup failed [status={}, exception={}]",
                fallbackStatus,
                ex.getClass().getSimpleName());
        return DnsRoutingRecords.ofStatus(host, fallbackStatus);
    }

    private static boolean hasTimeoutCause(Throwable ex) {
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth < 6) {
            if (cur instanceof SocketTimeoutException) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null && msg.toLowerCase(Locale.ROOT).contains("timed out")) {
                return true;
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    private static List<String> extractBoundedValues(Attribute attr, boolean stripTrailingDot) throws NamingException {
        if (attr == null || attr.size() == 0) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        NamingEnumeration<?> all = attr.getAll();
        try {
            while (all.hasMore() && out.size() < MAX_RECORDS_PER_TYPE) {
                Object raw = all.next();
                if (raw == null) {
                    continue;
                }
                String value = raw.toString().trim().toLowerCase(Locale.ROOT);
                if (stripTrailingDot && value.endsWith(".")) {
                    value = value.substring(0, value.length() - 1);
                }
                if (!value.isEmpty() && value.length() <= 253) {
                    out.add(value);
                }
            }
        } finally {
            all.close();
        }
        return out;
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
