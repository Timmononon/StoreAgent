package storeagent.identity;

import jakarta.servlet.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
class AbuseLimits {
  private final StringRedisTemplate redis;
  private final byte[] key;
  private final String prefix;
  private final DefaultRedisScript<Long> counter =
      new DefaultRedisScript<>(
          """
local t=redis.call('TIME')
local bucket=math.floor(tonumber(t[1])/tonumber(ARGV[2]))
local last=redis.call('HGET',KEYS[1],'window')
if tonumber(last)~=bucket then redis.call('HSET',KEYS[1],'window',bucket,'used',0) end
local used=redis.call('HINCRBY',KEYS[1],'used',tonumber(ARGV[3]))
redis.call('EXPIRE',KEYS[1],tonumber(ARGV[2])+1)
if used>tonumber(ARGV[1]) then return tonumber(ARGV[2])-(tonumber(t[1])%tonumber(ARGV[2])) end
return 0
""",
          Long.class);

  AbuseLimits(
      StringRedisTemplate redis,
      @Value("${RATE_LIMIT_HMAC_KEY}") String key,
      @Value("${RATE_LIMIT_KEY_PREFIX:storeagent}") String prefix) {
    this.redis = redis;
    this.key = key.getBytes(StandardCharsets.UTF_8);
    this.prefix = prefix;
  }

  final void check(String policy, String identity, int limit, int window, int cost) {
    try {
      Mac m = Mac.getInstance("HmacSHA256");
      m.init(new SecretKeySpec(key, "HmacSHA256"));
      String digest =
          HexFormat.of().formatHex(m.doFinal(identity.getBytes(StandardCharsets.UTF_8)));
      Long wait =
          redis.execute(
              counter,
              List.of(prefix + ":accounts:" + policy + ":" + digest),
              "" + limit,
              "" + window,
              "" + cost);
      if (wait == null) throw PublicFailure.unavailable();
      if (wait > 0) throw new Throttled(wait);
    } catch (PublicFailure known) {
      throw known;
    } catch (Exception unavailable) {
      throw new PublicFailure(503, "RATE_LIMIT_UNAVAILABLE", "限流服务暂时不可用");
    }
  }

  void source(HttpServletRequest req) {
    String path =
        org.springframework.web.util.UrlPathHelper.defaultInstance.getPathWithinApplication(req);
    int limit = 120, window = 60;
    if (path.equals("/auth/register")) {
      limit = 5;
      window = 3600;
    }
    if (path.equals("/auth/login")) limit = 10;
    String policy =
        path.startsWith("/v1/admin/users")
            ? "admin-users"
            : path.startsWith("/v1/me/") ? "me" : path;
    check(policy, req.getRemoteAddr(), limit, window, 1);
  }

  void username(HttpServletRequest req, String policy, String name, int limit, int window) {
    check(
        policy + "-name",
        req.getRemoteAddr() + "\u0000" + name.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT),
        limit,
        window,
        2);
  }
}

class Throttled extends PublicFailure {
  final long retry;

  Throttled(long retry) {
    super(429, "RATE_LIMITED", "请求过于频繁，请稍后再试");
    this.retry = retry;
  }
}
