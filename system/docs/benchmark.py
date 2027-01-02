"""ADC 并发与缓存压测脚本（纯 Python 标准库，无第三方依赖）。

覆盖三项简历/面试可复现的核心量化验证：
  1. 50 并发抢同一牙医时段（POST /api/appointments）→ 验证 PG GiST 排他约束 1 胜 49 个 409、0 撞车；
  2. 高频可约时段查询（GET /api/availability）→ 对比直查 DB（多日期冷查询）vs Redis Cache-Aside 命中吞吐与 P95 延迟；
  3. 短信验证码 10 并发突发（POST /api/public/sms-code）→ 验证 Redis Lua 滑动窗口 1 放行 9 拦截（429）。

用法：
  python3 system/docs/benchmark.py [http://127.0.0.1:8080]
"""

import concurrent.futures
import json
import statistics
import sys
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta

BASE = sys.argv[1].rstrip("/") if len(sys.argv) > 1 else "http://127.0.0.1:8080"
PW = "123456"


def call(method, path, body=None, token=None):
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            raw = resp.read().decode("utf-8")
            dt = (time.perf_counter() - t0) * 1000.0
            return resp.status, (json.loads(raw) if raw.strip() else None), dt
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8")
        dt = (time.perf_counter() - t0) * 1000.0
        try:
            return e.code, json.loads(raw), dt
        except Exception:
            return e.code, raw, dt


def percentile(samples, pct):
    if not samples:
        return 0.0
    s = sorted(samples)
    idx = min(len(s) - 1, max(0, int(len(s) * pct / 100.0)))
    return s[idx]


def main():
    print("=" * 78)
    print(f"ADC 并发与 Redis 缓存压测  目标: {BASE}")
    print("=" * 78)

    st, body, _ = call("POST", "/api/auth/login", {"username": "linxiaoyu", "password": PW})
    assert st == 200, f"前台登录失败: {st} {body}"
    token = body["token"]

    # 创建压测用患者
    phone = "136" + datetime.now().strftime("%H%M%S") + "88"
    st, patient, _ = call("POST", "/api/patients", {
        "fullName": "压测专员",
        "gender": "男",
        "phone": phone,
        "birthDate": "1995-01-01",
        "allowDuplicate": True,
    }, token=token)
    assert st in (200, 201), f"建档失败: {st} {patient}"
    patient_id = patient["patientId"]

    # ------------------------------------------------------------------
    # 压测 1：50 并发抢同一牙医时段（GiST 排他约束）
    # ------------------------------------------------------------------
    day = (datetime.now() + timedelta(days=18)).strftime("%Y-%m-%d")
    st, slots, _ = call("GET", f"/api/availability?date={day}&clinicId=1&treatmentItemIds=1&minutes=30")
    assert st == 200 and slots, f"未查到可用时段: {st} {slots}"
    slot = slots[-1]

    n_conc = 50
    barrier = threading.Barrier(n_conc)

    def book_once(_):
        barrier.wait()
        return call("POST", "/api/appointments", {
            "patientId": patient_id,
            "employeeId": slot["employeeId"],
            "clinicId": slot["clinicId"],
            "appointmentTime": slot["start"],
            "expectedMinutes": 30,
            "channel": "电话",
            "treatmentItemIds": [1],
            "note": "50并发压测",
        }, token=token)

    t0 = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=n_conc) as ex:
        results = list(ex.map(book_once, range(n_conc)))
    wall = time.perf_counter() - t0

    ok_ids = [b["appointment"]["appointmentId"] for s, b, _ in results if s in (200, 201)]
    c409 = sum(1 for s, _, _ in results if s == 409)
    other = [(s, b) for s, b, _ in results if s not in (200, 201, 409)]
    lat_book = [d for _, _, d in results]

    print(f"\n[1] 50 并发抢同一牙医时段 ({slot['dentistName']} @ {slot['start']})")
    print(f"    成功(201): {len(ok_ids)} | 排他冲突(409): {c409} | 其他异常: {len(other)}")
    print(f"    总耗时: {wall * 1000:.1f} ms | P50: {statistics.median(lat_book):.1f} ms | P95: {percentile(lat_book, 95):.1f} ms")
    assert len(ok_ids) == 1 and c409 == 49 and len(other) == 0, f"并发断言失败: {other}"

    # 取消压测单清理数据
    call("POST", f"/api/appointments/{ok_ids[0]}/status",
         {"action": "已取消", "cancelReason": "压测后自动清理"}, token=token)

    # ------------------------------------------------------------------
    # 压测 2：GET /api/availability（Redis Cache-Aside 命中吞吐 vs 冷查询）
    # ------------------------------------------------------------------
    st, cache_before, _ = call("GET", "/api/health/cache")
    # 冷查 25 个不同日期（强制未命中回源 PostgreSQL）
    cold_lat = []
    t_cold = time.perf_counter()
    for offset in range(1, 26):
        d = (datetime.now() + timedelta(days=offset)).strftime("%Y-%m-%d")
        s, _, dt = call("GET", f"/api/availability?date={d}&clinicId=1&treatmentItemIds=1&minutes=30")
        assert s == 200
        cold_lat.append(dt)
    cold_wall = time.perf_counter() - t_cold
    cold_qps = len(cold_lat) / cold_wall

    # 热查（300 次 / 12 并发，命中 Redis Cache-Aside）
    warm_url = f"/api/availability?date={day}&clinicId=1&treatmentItemIds=1&minutes=30"
    call("GET", warm_url)  # 预热 1 次
    n_warm = 300
    t_warm = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as ex:
        warm_res = list(ex.map(lambda _: call("GET", warm_url), range(n_warm)))
    warm_wall = time.perf_counter() - t_warm
    assert all(s == 200 for s, _, _ in warm_res)
    warm_lat = [d for _, _, d in warm_res]
    warm_qps = n_warm / warm_wall

    st, cache_after, _ = call("GET", "/api/health/cache")
    delta_hits = cache_after["hits"] - cache_before["hits"]
    delta_misses = cache_after["misses"] - cache_before["misses"]

    print(f"\n[2] GET /api/availability 读压测（PostgreSQL 冷查询 vs Redis Cache-Aside 12 并发）")
    print(f"    冷查询(25天直查PG): QPS={cold_qps:.1f} | P50={statistics.median(cold_lat):.2f} ms | P95={percentile(cold_lat, 95):.2f} ms")
    print(f"    热查询(300req/12c): QPS={warm_qps:.1f} | P50={statistics.median(warm_lat):.2f} ms | P95={percentile(warm_lat, 95):.2f} ms")
    print(f"    Redis 缓存观测: redisUp={cache_after['redisUp']} | 本轮 hits={delta_hits}, misses={delta_misses} | 累计命中率={cache_after['hitRatePct']}%")

    # ------------------------------------------------------------------
    # 压测 3：10 并发突发发码（Redis Lua 原子滑动窗口限流）
    # ------------------------------------------------------------------
    burst_phone = "135" + datetime.now().strftime("%H%M%S") + "77"
    n_sms = 10
    sms_barrier = threading.Barrier(n_sms)

    def send_sms(_):
        sms_barrier.wait()
        return call("POST", "/api/public/sms-code", {"phone": burst_phone})

    with concurrent.futures.ThreadPoolExecutor(max_workers=n_sms) as ex:
        sms_res = list(ex.map(send_sms, range(n_sms)))

    sms_200 = sum(1 for s, _, _ in sms_res if s == 200)
    sms_429 = sum(1 for s, _, _ in sms_res if s == 429)
    print(f"\n[3] 10 并发突发获取验证码 ({burst_phone}) — Redis Lua 原子滑动窗口")
    print(f"    放行(200): {sms_200} | 限流拦截(429): {sms_429}")
    assert sms_200 == 1 and sms_429 == 9, f"Lua 限流断言失败: 200={sms_200}, 429={sms_429}"

    print("\n全部压测与并发断言 PASSED!")


if __name__ == "__main__":
    main()
