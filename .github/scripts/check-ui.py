"""Run against the disposable CI emulator after installing aDrive."""

import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path


APP = "io.github.wlyzqm.adrive"
OUTPUT = Path("ui")


def adb(*args):
    return subprocess.check_output(["adb", "-s", "emulator-5554", *args], timeout=30)


def screen(*required):
    for _ in range(4):
        nodes = {}
        try:
            xml = adb("shell", "uiautomator dump /data/local/tmp/ui.xml >/dev/null && cat /data/local/tmp/ui.xml")
            root = ET.fromstring(xml)
        except (subprocess.CalledProcessError, ET.ParseError):
            # Window transitions can briefly leave UI Automator without a root node.
            time.sleep(0.5)
            continue
        for node in root.iter("node"):
            if node.get("package") != APP:
                continue
            left, top, right, bottom = map(int, re.findall(r"-?\d+", node.get("bounds")))
            if left >= right or top >= bottom:
                continue
            for key in ("text", "content-desc"):
                for label in node.get(key, "").strip().splitlines():
                    label = label.strip()
                    # Prefer the bottom tab when it has the same label as a page title.
                    point = ((left + right) // 2, (top + bottom) // 2)
                    if label not in nodes or point[1] > nodes[label][1]:
                        nodes[label] = point
        if all(item in nodes for item in required):
            return nodes
        time.sleep(0.5)
    raise AssertionError(f"未找到 {required}，当前可见 {list(nodes)}")


def tap(point):
    adb("shell", "input", "tap", str(point[0]), str(point[1]))


def capture(name):
    (OUTPUT / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p"))


def main():
    OUTPUT.mkdir(exist_ok=True)
    adb("logcat", "-b", "crash", "-c")
    adb("shell", "am", "start", "-W", "-n", f"{APP}/.MainActivity")
    agent = screen("向 Agent 获取配对码", "扫码配对", "粘贴配对码", "开始")
    capture("1-agent")
    tap(agent["开始"])
    start = screen("添加连接")
    capture("2-start")
    tap(start["添加连接"])
    agent = screen("扫码配对", "粘贴配对码", "设置")
    tap(agent["设置"])
    settings = screen("操控方式", "Root")
    assert "允许设备命令" not in settings
    tap(settings["Root"])
    root = screen("允许设备命令", "Shizuku")
    capture("3-root")
    tap(root["Shizuku"])
    shizuku = screen("允许设备命令", "无障碍", "授权Shizuku")
    tap(shizuku["无障碍"])
    settings = screen("操控方式", "授权无障碍")
    assert "允许设备命令" not in settings
    if not {"关于 aDrive", "检查更新"}.intersection(settings):
        adb("shell", "input", "swipe", "360", "1220", "360", "360", "350")
        screen("检查更新")
    capture("3-settings")
    if "开源致谢" not in settings:
        adb("shell", "input", "swipe", "360", "1220", "360", "360", "350")
    tap(screen("开源致谢")["开源致谢"])
    screen("Miuix", "Shizuku API")
    capture("4-credits")


if __name__ == "__main__":
    try:
        main()
    except Exception:
        capture("failed")
        raise
    finally:
        crashes = adb("logcat", "-b", "crash", "-d").decode(errors="replace")
        if APP in crashes:
            raise AssertionError(crashes)
