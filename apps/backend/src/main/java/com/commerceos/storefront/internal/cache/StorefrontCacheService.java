package com.commerceos.storefront.internal.cache;

import com.commerceos.storefront.application.StorefrontDtos.StorefrontPageResponse;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontThemeResponse;
import com.commerceos.storefront.internal.config.StorefrontProperties;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tenant-scoped, revision-fenced Redis cache for published storefront theme metadata, published
 * page slug index, and published page content. Uses atomic Lua compare-and-set scripts to prevent
 * stale read-through refills or out-of-order invalidation regressions. Never issues {@code FLUSHDB},
 * {@code FLUSHALL}, or global key scans. Draft previews bypass this cache completely.
 */
@Service
public class StorefrontCacheService {

    public static final String SCOPE_THEME = "theme";
    public static final String SCOPE_PAGE_PREFIX = "page:";
    private static final String KEY_PREFIX = "cos:sf:v1:";
    private static final long FENCE_TTL_MS = Duration.ofHours(24).toMillis();
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private static final String SET_IF_GEN_MATCH_LUA = """
            local current = redis.call('GET', KEYS[1])
            if not current then
              current = '0'
            end
            if current == ARGV[1] then
              redis.call('SET', KEYS[2], ARGV[2], 'PX', ARGV[3])
              return 1
            end
            return 0
            """;

    private static final String FENCED_INVALIDATE_LUA = """
            local cur = tonumber(redis.call('GET', KEYS[1]))
            local incoming = tonumber(ARGV[1])
            if cur and incoming < cur then
              return 0
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            redis.call('DEL', KEYS[2])
            if KEYS[3] and KEYS[3] ~= '' then
              redis.call('DEL', KEYS[3])
            end
            redis.call('INCR', KEYS[4])
            return 1
            """;

    private static final Logger log = LoggerFactory.getLogger(StorefrontCacheService.class);

    private final StringRedisTemplate redisTemplate;
    private final JsonMapper jsonMapper;
    private final boolean enabled;
    private final long ttlMs;
    private final DefaultRedisScript<Long> setIfGenMatchScript;
    private final DefaultRedisScript<Long> fencedInvalidateScript;

    public StorefrontCacheService(
            StringRedisTemplate redisTemplate, JsonMapper jsonMapper, StorefrontProperties properties) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        StorefrontProperties.CacheProperties cacheProps = properties.cache();
        this.enabled = cacheProps.enabled();
        this.ttlMs = Math.max(1000L, cacheProps.ttl().toMillis());
        this.setIfGenMatchScript = new DefaultRedisScript<>(SET_IF_GEN_MATCH_LUA, Long.class);
        this.fencedInvalidateScript = new DefaultRedisScript<>(FENCED_INVALIDATE_LUA, Long.class);
    }

    public String currentGen(UUID tenantId) {
        if (!enabled) {
            return "0";
        }
        try {
            String value = redisTemplate.opsForValue().get(genKey(tenantId));
            return value == null ? "0" : value;
        } catch (DataAccessException ex) {
            log.warn(
                    "Storefront cache gen read failed [tenantId={}]: {}",
                    tenantId,
                    ex.getClass().getSimpleName());
            return "0";
        }
    }

    public Optional<StorefrontThemeResponse> getCachedTheme(UUID tenantId) {
        return readJson(tenantId, themeKey(tenantId), StorefrontThemeResponse.class);
    }

    public void putCachedTheme(UUID tenantId, String observedGen, StorefrontThemeResponse theme) {
        if (theme == null) {
            return;
        }
        writeJsonIfGenMatches(tenantId, observedGen, themeKey(tenantId), theme);
    }

    public Optional<List<String>> getCachedPublishedSlugs(UUID tenantId) {
        if (!enabled) {
            return Optional.empty();
        }
        try {
            String raw = redisTemplate.opsForValue().get(slugsKey(tenantId));
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(List.copyOf(jsonMapper.readValue(raw, STRING_LIST_TYPE)));
        } catch (DataAccessException | JacksonException ex) {
            log.warn(
                    "Storefront cache slugs read failed [tenantId={}]: {}",
                    tenantId,
                    ex.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    public void putCachedPublishedSlugs(UUID tenantId, String observedGen, List<String> slugs) {
        if (slugs == null) {
            return;
        }
        writeJsonIfGenMatches(tenantId, observedGen, slugsKey(tenantId), slugs);
    }

    public Optional<StorefrontPageResponse> getCachedPage(UUID tenantId, String slug) {
        return readJson(tenantId, pageKey(tenantId, slug), StorefrontPageResponse.class);
    }

    public void putCachedPage(UUID tenantId, String slug, String observedGen, StorefrontPageResponse page) {
        if (page == null) {
            return;
        }
        writeJsonIfGenMatches(tenantId, observedGen, pageKey(tenantId, slug), page);
    }

    /**
     * Strict fenced invalidation used by the durable outbox handler. Propagates Redis errors so
     * {@code OutboxCoordinator} retries with exponential backoff until Redis recovers.
     */
    public boolean invalidateFencedStrict(UUID tenantId, String scope, long invalidationSeq) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(scope, "scope must not be null");
        if (!enabled) {
            return true;
        }
        if (SCOPE_THEME.equals(scope)) {
            Long res = redisTemplate.execute(
                    fencedInvalidateScript,
                    List.of(fenceKey(tenantId, SCOPE_THEME), themeKey(tenantId), "", genKey(tenantId)),
                    Long.toString(invalidationSeq),
                    Long.toString(FENCE_TTL_MS));
            return res != null && res == 1L;
        }
        if (scope.startsWith(SCOPE_PAGE_PREFIX)) {
            String slug = scope.substring(SCOPE_PAGE_PREFIX.length());
            if (slug.isBlank()) {
                throw new IllegalArgumentException("Invalid storefront cache invalidation page scope.");
            }
            Long res = redisTemplate.execute(
                    fencedInvalidateScript,
                    List.of(fenceKey(tenantId, scope), pageKey(tenantId, slug), slugsKey(tenantId), genKey(tenantId)),
                    Long.toString(invalidationSeq),
                    Long.toString(FENCE_TTL_MS));
            return res != null && res == 1L;
        }
        throw new IllegalArgumentException("Unsupported storefront cache invalidation scope: " + scope);
    }

    /**
     * Best-effort post-commit invalidation hint for low latency. Failures are logged and ignored
     * because the durable {@code STOREFRONT_CONTENT_INVALIDATED} outbox event guarantees recovery.
     */
    public boolean invalidateFencedBestEffort(UUID tenantId, String scope, long invalidationSeq) {
        try {
            return invalidateFencedStrict(tenantId, scope, invalidationSeq);
        } catch (DataAccessException ex) {
            log.warn(
                    "Best-effort storefront cache invalidation failed; durable outbox will retry [tenantId={}, scope={}]: {}",
                    tenantId,
                    scope,
                    ex.getClass().getSimpleName());
            return false;
        }
    }

    public static String genKey(UUID tenantId) {
        return KEY_PREFIX + tenantId + ":gen";
    }

    public static String themeKey(UUID tenantId) {
        return KEY_PREFIX + tenantId + ":theme";
    }

    public static String slugsKey(UUID tenantId) {
        return KEY_PREFIX + tenantId + ":slugs";
    }

    public static String pageKey(UUID tenantId, String slug) {
        return KEY_PREFIX + tenantId + ":page:" + slug;
    }

    public static String fenceKey(UUID tenantId, String scope) {
        return KEY_PREFIX + tenantId + ":fence:" + scope;
    }

    private <T> Optional<T> readJson(UUID tenantId, String key, Class<T> type) {
        if (!enabled) {
            return Optional.empty();
        }
        try {
            String raw = redisTemplate.opsForValue().get(key);
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(jsonMapper.readValue(raw, type));
        } catch (DataAccessException | JacksonException ex) {
            log.warn(
                    "Storefront cache read failed [tenantId={}, keyType={}]: {}",
                    tenantId,
                    type.getSimpleName(),
                    ex.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private void writeJsonIfGenMatches(UUID tenantId, String observedGen, String key, Object value) {
        if (!enabled) {
            return;
        }
        try {
            String payload = jsonMapper.writeValueAsString(value);
            redisTemplate.execute(
                    setIfGenMatchScript,
                    List.of(genKey(tenantId), key),
                    observedGen == null ? "0" : observedGen,
                    payload,
                    Long.toString(ttlMs));
        } catch (DataAccessException | JacksonException ex) {
            log.warn(
                    "Storefront cache write failed [tenantId={}]: {}",
                    tenantId,
                    ex.getClass().getSimpleName());
        }
    }
}
