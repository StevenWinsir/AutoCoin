"""
本地联调用的“假模型”：OpenAI 兼容 /v1/chat/completions，按脚本返回动作。
只用于在模拟器上验证 App 的请求格式、图片编码、自动降级、解析、执行、拦截与日志，不做任何真实判断。
用法：python3 tools/mock_llm.py [--port 8765] [--reject-schema] [--reject-max-tokens] [--scenario basic|rotation|loop|countdown|waitloop|swipe|cooldown|giveup|skiplow] [--no-skip-field] [--latency 秒]
      [--fail-from N --fail-count M]（第 N 次请求起连续 M 次返回 503，测网络退避/暂停）
场景：basic = 第 2 轮链路测试；rotation = 每个 App：等待→“关闭”(领取)→重复领取标记→等待→“关闭”(领取)→done；
      loop = 在“网络”页和首页之间来回点，测循环检测与分级恢复
      v1.2：floor = FakeAd 领取后报 reward_coins（测金币下限：连续 2 次低于下限停掉这一项）
            thirdparty = FakeAd 倒计时定住后一直 wait（测：程序发现倒计时停住 + 第三方文字，退出这一轮）
            pingpong = 抖音真机那种“去看视频 ↔ 赚钱”来回点（坐标有抖动），测循环检测 + 【本次已发现】提醒
      swipe 场景也会读挂件下的“金币 N”报 coins，看到“去体验”报 third_party
模拟器里 Base URL 填 http://10.0.2.2:8765/v1
"""
import base64
import json
import time
import re
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer

ARGS = sys.argv[1:]
PORT = int(ARGS[ARGS.index("--port") + 1]) if "--port" in ARGS else 8765
STATE = {"reject_schema": "--reject-schema" in ARGS, "reject_mt": "--reject-max-tokens" in ARGS, "n": 0}
SCENARIO = ARGS[ARGS.index("--scenario") + 1] if "--scenario" in ARGS else "basic"
LATENCY = float(ARGS[ARGS.index("--latency") + 1]) if "--latency" in ARGS else 0.0
FAIL_FROM = int(ARGS[ARGS.index("--fail-from") + 1]) if "--fail-from" in ARGS else 0
FAIL_COUNT = int(ARGS[ARGS.index("--fail-count") + 1]) if "--fail-count" in ARGS else 0


def find_mark(elements, word):
    for line in elements.splitlines():
        m = re.match(r'#(\d+) "([^"]*)"', line)
        if m and word in m.group(2):
            return int(m.group(1))
    return None


def act(**kw):
    base = {"observation": "", "reason": "", "action": "wait", "mark": None, "x": None, "y": None,
            "direction": None, "distance": None, "seconds": None, "reward_done": False, "next_min": None,
            "reward_coins": None, "reward_kind": None, "skip_coins": None}
    base.update(kw)
    return json.dumps(base, ensure_ascii=False)


def decide(text):
    m_step = re.search(r"第 (\d+) 步", text)
    step_no = int(m_step.group(1)) if m_step else 0
    if step_no == 1:
        STATE["k"] = 0
    STATE["k"] = STATE.get("k", 0) + 1
    step = STATE["k"]  # 按“第几次调用模型”走脚本（本地等待等步骤不调用模型）
    elements = text.split("【界面元素清单】", 1)[-1]
    feedback = text.split("【程序反馈】", 1)[-1].split("【界面元素清单】", 1)[0].strip()
    app = (re.search(r"App：([^；]+)", text) or [None, "?"])[1]
    if SCENARIO == "rotation":
        script = {
            1: lambda: act(observation=f"{app} 广告倒计时", reason="等倒计时", action="wait", seconds=2),
            2: lambda: act(observation="已成功领取", reason="关闭广告", action="swipe", direction="down", distance=0.2, reward_done=True),
            3: lambda: act(observation="再看1个", reason="立即领取（模型重复标记）", action="swipe", direction="down", distance=0.2, reward_done=True),
            4: lambda: act(observation="广告倒计时", reason="等倒计时", action="wait", seconds=2),
            5: lambda: act(observation="已成功领取", reason="关闭广告", action="swipe", direction="down", distance=0.2, reward_done=True),
            6: lambda: act(observation=f"{app} 任务完成", reason="按钮显示明日再来", action="done"),
        }
        return script.get(step, script[6])(), step, feedback
    if SCENARIO == "countdown":
        # 照新版系统提示词：seconds 填屏幕上显示的剩余秒数，不加余量
        m = re.search(r'"(\d+)秒后可领取', elements)
        if "已成功领取" in elements:
            x = find_mark(elements, "×")
            return act(observation="已成功领取", reason="点 ×", action="tap_mark", mark=x, reward_done=True), step, feedback
        if m:
            return act(observation=f"{m.group(1)}秒后可领取", reason="等倒计时", action="wait", seconds=int(m.group(1))), step, feedback
        if "广告页已关闭" in elements:
            return act(observation="已关闭", reason="结束", action="done"), step, feedback
        return act(observation="加载中", reason="等加载", action="wait", seconds=3), step, feedback
    if SCENARIO == "waitloop":
        if "已成功领取" in elements and "连续等待" in feedback:
            x = find_mark(elements, "×")
            return act(observation="已成功领取", reason="听反馈，点 ×", action="tap_mark", mark=x), step, feedback
        if "广告页已关闭" in elements:
            return act(observation="已关闭", reason="结束", action="done"), step, feedback
        return act(observation="看不清", reason="再等等（模拟模型一直等）", action="wait", seconds=20), step, feedback
    if SCENARIO in ("floor", "thirdparty"):
        m = re.search(r'"(\d+)秒后可领取(\d+)金币', elements)
        got = re.search(r'已成功领取(\d+)金币', elements)
        if got:
            return act(observation=got.group(0), reason="点 × 领取", action="tap_mark", mark=find_mark(elements, "×"),
                       reward_done=True, reward_coins=int(got.group(1)), reward_kind="ad"), step, feedback
        if "广告页已关闭" in elements:
            again = find_mark(elements, "再看一个")
            if again:
                return act(observation="再看一个", reason="继续看广告", action="tap_mark", mark=again), step, feedback
            return act(observation="已关闭", reason="结束", action="done"), step, feedback
        if m:
            # thirdparty：模拟模型没注意到横幅，一直按倒计时等（旧版就是这样陷入循环）
            return act(observation=f"{m.group(1)}秒后可领取", reason="等倒计时", action="wait", seconds=int(m.group(1))), step, feedback
        return act(observation="加载中", reason="等加载", action="wait", seconds=3), step, feedback
    if SCENARIO == "pingpong":
        # 抖音真机：赚钱页点“去看视频”跳到首页视频流，再点“赚钱”回来……坐标每次抖一点
        jitter = (step * 13) % 40 - 20
        if step % 2 == 1:
            return act(observation="赚钱页 新人看视频赚金币", reason="点去看视频", action="tap_xy", x=820 + jitter, y=400), step, feedback
        return act(observation="首页视频流", reason="回赚钱页", action="tap_xy", x=500 + jitter, y=950), step, feedback
    if SCENARIO == "swipe":
        # 刷视频：检查请求（不同的 JSON 格式）+ 回到视频流的 AI 小循环
        if "【刷视频检查】" in text:
            cm = re.search(r'"金币 (\d+)"', elements)
            coins = int(cm.group(1)) if cm else None
            if "去体验" in elements:
                return json.dumps({"state": "third_party", "widget": None, "coins": coins, "reason": "要打开淘宝体验30秒才继续给金币"}, ensure_ascii=False), step, feedback
            if "恭喜获得" in elements:
                return json.dumps({"state": "not_feed", "widget": None, "coins": None, "reason": "有弹窗挡住"}, ensure_ascii=False), step, feedback
            m = re.search(r'"金币计时" \((\d+),(\d+)\)', elements)
            if m:
                x, y = int(m.group(1)), int(m.group(2))
                return json.dumps({"state": "feed", "widget": [x - 80, y - 36, x + 80, y + 36], "coins": coins, "reason": "视频流，左侧金币圈"}, ensure_ascii=False), step, feedback
            return json.dumps({"state": "not_feed", "widget": None, "coins": None, "reason": "看不到金币挂件"}, ensure_ascii=False), step, feedback
        if "恭喜获得" in elements:
            return act(observation="金币弹窗", reason="关闭弹窗", action="tap_mark", mark=find_mark(elements, "关闭")), step, feedback
        return act(observation="视频流", reason="已在视频流", action="done"), step, feedback
    if SCENARIO == "cooldown":
        # 每个 App 第一次来：done + next_min=1（模拟“18:02 后再来”）；第二次来：done + null（明日再来）
        if "【刷视频检查】" in text:  # 冷却空档里刷视频：总说“在视频流”，挂件框固定（被测 App 里圈不会动 → 应判定金币不涨）
            return json.dumps({"state": "feed", "widget": [40, 400, 200, 480], "reason": "视频流"}, ensure_ascii=False), step, feedback
        visits = STATE.setdefault("visits", {})
        if step == 1:
            visits[app] = visits.get(app, 0) + 1
        if step == 1:
            return act(observation=f"{app} 广告倒计时", reason="等倒计时", action="wait", seconds=2), step, feedback
        if step == 2:
            return act(observation="已成功领取", reason="关闭广告", action="swipe", direction="down", distance=0.2, reward_done=True), step, feedback
        if visits[app] == 1:
            return act(observation="按钮显示 00:45 倒计时", reason="冷却中", action="done", next_min=1), step, feedback
        return act(observation="明日再来", reason="今天做完了", action="done"), step, feedback
    if SCENARIO == "skiplow":
        # v1.3.2：FakeTaskActivity——任务页点「去观看」弹出“看一个视频额外获得18金币”，低于下限就点「放弃」。
        # 模拟真机里 AI 放弃后又回去点同一个任务（以前无休止循环）；程序应在第 2 次放弃后停掉看广告、结束这个 App。
        # --no-skip-field：不填 skip_coins，只在理由里写“低于下限”（测兜底识别）
        offer = re.search(r'额外获得(\d+)金币', elements)
        if offer:
            n = int(offer.group(1))
            kw = {} if "--no-skip-field" in ARGS else {"skip_coins": n, "reward_kind": "ad"}
            return act(observation=f"弹窗：额外获得{n}金币", reason=f"{n}金币低于下限50，放弃不看", action="tap_mark",
                       mark=find_mark(elements, "放弃"), **kw), step, feedback
        if "今天不再看广告" in feedback:
            STATE["ads_off"] = True
        if STATE.get("ads_off"):
            return act(observation="任务页", reason="看广告已停掉，没有别的任务", action="done"), step, feedback
        go = find_mark(elements, "去观看")
        if go:
            return act(observation="任务页 看广告赚金币", reason="点去观看", action="tap_mark", mark=go), step, feedback
        return act(observation="?", reason="等加载", action="wait", seconds=2), step, feedback
    if SCENARIO == "giveup":
        # v1.3.1：第 1 次来：领 1 次后 give_up（以前这个 App 今天就不再来、轮转直接“结束”）；
        # 以后每次来：done 不带倒计时（以前直接算完成；现在先复查一次，复查也空跑才算完成）
        visits = STATE.setdefault("visits", {})
        if step == 1:
            visits[app] = visits.get(app, 0) + 1
        if visits[app] == 1:
            if step == 1:
                return act(observation=f"{app} 广告倒计时", reason="等倒计时", action="wait", seconds=2), step, feedback
            if step == 2:
                return act(observation="已成功领取", reason="关闭广告", action="swipe", direction="down", distance=0.2, reward_done=True), step, feedback
            return act(observation="找不到入口", reason="页面异常，放弃", action="give_up"), step, feedback
        return act(observation="没看到任务", reason="今天做完了", action="done"), step, feedback
    if SCENARIO == "loop":
        if step % 2 == 1:
            m = find_mark(elements, "网络") or find_mark(elements, "Network")
            out = act(observation="首页", reason="点网络", action="tap_mark", mark=m) if m else act(observation="?", reason="返回", action="back")
        else:
            out = act(observation="网络页", reason="返回", action="back")
        return out, step, feedback
    script = {
        1: lambda: act(observation="设置首页", reason="点网络", action="tap_mark",
                       mark=find_mark(elements, "网络") or find_mark(elements, "Network") or 1),
        2: lambda: act(observation="网络页", reason="返回", action="back"),
        3: lambda: act(observation="设置首页", reason="往下看", action="swipe", direction="up", distance=0.4),
        4: lambda: act(observation="设置首页", reason="等一下", action="wait", seconds=3),
        5: lambda: act(observation="设置首页", reason="测试拦截：点含禁点词的元素", action="tap_mark",
                       mark=find_mark(elements, "应用") or find_mark(elements, "Apps") or 1),
        6: lambda: "抱歉我不确定该做什么",  # 测试解析失败
        7: lambda: "```json\n" + act(observation="设置首页", reason="坐标点击测试", action="tap_xy", x=500, y=300,
                                     reward_done=True) + "\n```",
        8: lambda: act(observation="完成", reason="脚本结束", action="done"),
    }
    out = script.get(step, script[8])()
    return out, step, feedback


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def send_json(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        req = json.loads(raw)
        if LATENCY:
            time.sleep(LATENCY)  # 模拟真实模型 2~4 秒的思考时间
        STATE["n"] += 1
        has_auth = bool(self.headers.get("Authorization"))
        rf = (req.get("response_format") or {}).get("type")
        msgs = req["messages"]
        parts = msgs[1]["content"]
        text = next(p["text"] for p in parts if p["type"] == "text")
        img = next((p["image_url"]["url"] for p in parts if p["type"] == "image_url"), None)
        img_info = "无图"
        if img:
            data = base64.b64decode(img.split(",", 1)[1])
            jpeg = data[:3] == b"\xff\xd8\xff"
            # 从 JPEG SOF0/SOF2 段读宽高
            w = h = None
            i = 2
            while i < len(data) - 9:
                if data[i] == 0xFF and data[i + 1] in (0xC0, 0xC2):
                    h = int.from_bytes(data[i + 5:i + 7], "big")
                    w = int.from_bytes(data[i + 7:i + 9], "big")
                    break
                i += 1
            img_info = f"jpeg={jpeg} {w}x{h} {len(data)//1024}KB"
        STATE.setdefault("user_chars", []).append(len(text))
        print(f"[req {STATE['n']}] model={req.get('model')} auth={has_auth} rf={rf} "
              f"temp={req.get('temperature')} max_tokens={req.get('max_tokens')} mct={req.get('max_completion_tokens')} "
              f"img={img_info} sys={len(msgs[0]['content'])}字 user={len(text)}字" + (" [带【本次已发现】提醒]" if "【本次已发现" in text else ""), flush=True)

        if STATE["reject_schema"] and rf == "json_schema":
            STATE["reject_schema"] = False
            return self.send_json(400, {"error": {"message": "response_format type json_schema is not supported by this model"}})
        if STATE["reject_mt"] and "max_tokens" in req:
            STATE["reject_mt"] = False
            return self.send_json(400, {"error": {"message": "Unsupported parameter: 'max_tokens' is not supported with this model. Use 'max_completion_tokens' instead."}})

        if FAIL_COUNT and FAIL_FROM <= STATE["n"] < FAIL_FROM + FAIL_COUNT:
            print(f"    -> 503（模拟服务端故障 {STATE['n'] - FAIL_FROM + 1}/{FAIL_COUNT}）", flush=True)
            return self.send_json(503, {"error": {"message": "mock overloaded"}})
        if "纯色图片" in text:
            content, note = '{"ok":true,"color":"红"}', "连接测试"
        else:
            content, step, fb = decide(text)
            note = f"step={step} feedback={fb[:120]!r}"
        print(f"    -> {note} | {content[:160]}", flush=True)
        self.send_json(200, {
            "id": "mock", "object": "chat.completion", "model": req.get("model"),
            "choices": [{"index": 0, "message": {"role": "assistant", "content": content}, "finish_reason": "stop"}],
            # 系统提示词 + 任务提示词前缀可被服务端缓存：模拟 1200 个缓存命中
            "usage": {"prompt_tokens": 1500 + len(text), "completion_tokens": 60, "total_tokens": 1560 + len(text),
                      "prompt_tokens_details": {"cached_tokens": 1200}},
        })


if __name__ == "__main__":
    print(f"mock llm on 127.0.0.1:{PORT} reject_schema={STATE['reject_schema']} reject_mt={STATE['reject_mt']}", flush=True)
    HTTPServer(("127.0.0.1", PORT), H).serve_forever()
