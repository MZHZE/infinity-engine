"""Run with python check-coop.py path/to/desktop.jar [path/to/infinity-mod]. Requires JDK 17+ and an SDL display."""
import os
import pathlib
import subprocess
import sys
import tempfile
import time


def check():
    jar = pathlib.Path(sys.argv[1]).resolve(strict=True)
    mods = [str(pathlib.Path(p).resolve(strict=True)) for p in sys.argv[2:]]
    base = pathlib.Path(tempfile.mkdtemp(prefix="mindustry-coop-"))
    print(f"Test profiles and logs in {base}", flush=True)
    source = pathlib.Path(__file__).with_name("NetworkCheck.java")
    subprocess.run(["javac", "-proc:none", "--release", "17", "-encoding", "UTF-8", "-cp",
                    str(jar), "-d", str(base / "tests"), str(source)], check=True)
    for stage in ("new", "restore", "planet"):
        run = base / stage
        run.mkdir()
        clients = []
        try:
            for index in range(1 if stage == "planet" else 3):
                work = base / str(index)
                work.mkdir(exist_ok=True)
                with (run / str(index)).open("wb") as log:
                    clients.append(subprocess.Popen([
                        "java", "-Xmx768m", "-XX:ActiveProcessorCount=2", "-Dfile.encoding=UTF-8",
                        "-cp", str(base / "tests") + os.pathsep + str(jar),
                        "mindustry.coop.NetworkCheck", str(index), str(run), stage, *mods
                    ], cwd=work, stdout=log, stderr=subprocess.STDOUT,
                        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0)))
            deadline = time.monotonic() + 105
            while time.monotonic() < deadline:
                if any(c.poll() not in (0, None) for c in clients) or all(c.poll() is not None for c in clients):
                    break
                time.sleep(0.5)
            for index, client in enumerate(clients):
                log = (run / str(index)).read_text(errors="replace")
                if client.poll() != 0 or "[E]" in log or "PASS" not in log:
                    raise RuntimeError(f"Failure in {stage}, client {index}\n{log[-1800:]}")
                for line in log.splitlines():
                    if line.startswith(("WORLD ", "TECH ", "BUILT ", "RESTORED ", "RETURN ", "PASS ")):
                        print(stage, index, line)
            if stage == "restore":
                logs = "\n".join(p.read_text(errors="replace") for p in (base / "0").rglob("server.log"))
                for index in (1, 2):
                    if f"Player{index} has connected. [10000{index}]" not in logs:
                        raise AssertionError(f"Missing relay identity {index}")
                print("PASS Steam relay account mapping")
        finally:
            for client in clients:
                if client.poll() is None:
                    client.terminate()
                client.wait(timeout=25)


if __name__ == "__main__":
    check()
