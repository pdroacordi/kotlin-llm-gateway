-- KEYS[1]  llmgw:rl:{<team>}
-- ARGV     1, 2  limit of requests and of tokens per minute; 0: no such limit
--          3, 4  requests and tokens that must fit; 0: do not check
--          5, 6  requests and tokens to add; negative gives back
-- Returns  allowed (1 or 0), then for requests and for tokens: remaining, reset ms, wait ms
local WINDOW_US = 60000000
local MAX_WINDOWS = 6 -- one minute in use and five of debt
local ROUNDING = 1e-6 -- a level is stored with six decimals
local MARGIN_MS = 1000

-- Redis's clock: the only one all replicas share.
local clock = redis.call('TIME')
local now = tonumber(clock[1]) * 1000000 + tonumber(clock[2])
-- Each level has its own time, so a caller that does not know a limit yet leaves its bucket as it is.
local saved = redis.call('HMGET', KEYS[1], 'r', 'ra', 't', 'ta')

local function reset(level, limit) return math.ceil(level * 60000 / limit) end

local function bucket(field, used, at, limit, need, add)
  used, at = tonumber(used or 0), tonumber(at or now)
  if limit == 0 then return { limit = 0, held = used > 0, wait = 0, remaining = 0, reset = 0 } end
  local cap = limit * MAX_WINDOWS
  -- Never negative: after a failover the new primary's clock can be behind.
  local level = math.max(0, math.min(used, cap) - math.max(0, now - at) * limit / WINDOW_US)
  local over = level + need - limit
  local wait = 0
  if need > 0 and over > ROUNDING then wait = math.ceil(over * 60000 / limit) end
  return { field = field, limit = limit, level = level, after = math.max(0, math.min(level + add, cap)),
    wait = wait, ahead = at > now }
end

local r = bucket('r', saved[1], saved[2], tonumber(ARGV[1]), tonumber(ARGV[3]), tonumber(ARGV[5]))
local t = bucket('t', saved[3], saved[4], tonumber(ARGV[2]), tonumber(ARGV[4]), tonumber(ARGV[6]))
local allowed = r.wait == 0 and t.wait == 0
local held = r.held or t.held
local drained = 0
for _, b in ipairs({ r, t }) do
  if b.limit > 0 then
    if allowed then b.level = b.after end
    b.remaining = math.max(0, math.floor(b.limit - b.level + ROUNDING))
    b.reset = reset(b.level, b.limit)
    drained = math.max(drained, b.reset)
  end
end

local expiry = redis.call('PTTL', KEYS[1])
if allowed and drained == 0 and not held then
  redis.call('DEL', KEYS[1])
else
  for _, b in ipairs({ r, t }) do
    if b.limit > 0 and (allowed or b.ahead) then
      redis.call('HSET', KEYS[1], b.field, string.format('%.6f', b.level), b.field .. 'a', string.format('%.0f', now))
    end
  end
  -- A refusal writes only what no longer fits. Writing each time would round away a drain under six decimals, and
  -- comparing with the margin would do it each time.
  if allowed or r.ahead or t.ahead or expiry < drained then
    local ttl = drained + MARGIN_MS
    -- The use of a limit this caller did not name drains at a rate only the last expiry knows.
    if held then ttl = math.max(ttl, expiry) end
    redis.call('PEXPIRE', KEYS[1], ttl)
  end
end

return { allowed and 1 or 0, r.remaining, r.reset, r.wait, t.remaining, t.reset, t.wait }
