-- 多级令牌桶：所有桶都至少有 1 个令牌才一起扣减，任意一个不够就都不扣。
-- KEYS[i]          第 i 个桶的 key（Hash：tokens 当前令牌数，ts 上次补充的时间，毫秒）
-- ARGV[2i-1]       第 i 个桶的容量
-- ARGV[2i]         第 i 个桶每补 1 个令牌需要的毫秒数
-- 返回 {1, 0} 表示放行；{0, waitMs} 表示拒绝，waitMs 是最快多久以后能再试。

-- 用 Redis 服务端时间，避免多个应用实例时钟不一致。
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

local buckets = {}
local waitMs = 0
for i = 1, #KEYS do
    local capacity = tonumber(ARGV[2 * i - 1])
    local interval = tonumber(ARGV[2 * i])
    local state = redis.call('HMGET', KEYS[i], 'tokens', 'ts')
    local tokens = tonumber(state[1])
    local ts = tonumber(state[2])
    if tokens == nil or ts == nil then
        -- 新桶（或过期删掉的桶）按满桶处理。
        tokens = capacity
        ts = now
    end

    -- 按时间差一次性补令牌，不用定时任务。ts 只前进整数个 interval，保留不满 1 个令牌的余量。
    if now > ts then
        local added = math.floor((now - ts) / interval)
        if added > 0 then
            tokens = math.min(capacity, tokens + added)
            ts = ts + added * interval
        end
    end
    -- 桶满时不再累积时间，下一个令牌从现在开始计时。
    if tokens >= capacity then
        ts = now
    end

    if tokens < 1 then
        local wait = interval - (now - ts)
        if wait > waitMs then waitMs = wait end
    end
    buckets[i] = { tokens, ts, capacity * interval }
end

if waitMs > 0 then
    return { 0, waitMs }
end

for i = 1, #KEYS do
    local b = buckets[i]
    redis.call('HSET', KEYS[i], 'tokens', b[1] - 1, 'ts', b[2])
    -- 过了"补满一桶"的时间，桶一定是满的，和 key 不存在等价，可以直接过期删掉。
    redis.call('PEXPIRE', KEYS[i], b[3])
end
return { 1, 0 }
