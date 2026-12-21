"""Black-box test of the installed Katalyzer, MySQL, and iCAT in Chromium."""

import json
import os
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from contextlib import ExitStack, contextmanager
from pathlib import Path
from string import Template
from urllib.error import HTTPError, URLError
from urllib.request import urlopen

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
KATALYZER = ROOT / "katalyze/build/install/katalyzer/bin/katalyzer"


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


@contextmanager
def service(work, command, **env):
    log = work / (Path(command[0]).name + ".log")
    with log.open("wb") as out:
        process = subprocess.Popen(command, cwd=work, stdout=out, stderr=subprocess.STDOUT,
                                   env={**os.environ, **env})
    try:
        yield process
    except BaseException:
        lines = log.read_text(errors="replace").splitlines()
        if log.name == "php.log":
            lines = [line for line in lines if "PHP" in line or "Uncaught" in line or "[5" in line]
        else:
            lines = [line for line in lines if "DEBUG" not in line]
        print(f"--- {log.name} ---", *lines[-20:], sep="\n", file=sys.stderr)
        raise
    finally:
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def wait_for(process, description, check):
    deadline = time.monotonic() + 30
    last_error = None
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"Process exited while waiting for {description}")
        try:
            if check():
                return
        except HTTPError as error:
            error.close()
            if error.code != 404:  # No scoreboard until the first publication.
                raise
            last_error = error
        except (URLError, subprocess.CalledProcessError, TimeoutError) as error:
            last_error = error
        time.sleep(0.2)
    raise TimeoutError(f"Waiting for {description}") from last_error


def get(url):
    with urlopen(url, timeout=3) as response:
        return json.load(response)


def start_mysql(stack, work):
    # The production schema drops tables. Only use a socket in our new private directory.
    data = work / "db"
    sock = work / "mysql.sock"
    server = ["mysqld", "--no-defaults", f"--datadir={data}", "--secure-file-priv=NULL"]
    init = subprocess.run([*server, "--initialize-insecure"], cwd=work,
                          stderr=subprocess.PIPE, text=True, timeout=60)
    if init.returncode:
        raise RuntimeError(init.stderr)
    db_port = free_port()
    db = stack.enter_context(service(work, [
        *server, "--mysqlx=OFF", f"--socket={sock}",
        "--bind-address=127.0.0.1", f"--port={db_port}", "--skip-name-resolve",
    ]))

    def sql(query):
        return subprocess.check_output(
            ["mysql", "--no-defaults", "--no-login-paths", "--user=root", "--protocol=socket",
             f"--socket={sock}", "-BN"],
            input=query, text=True, timeout=10).strip()

    wait_for(db, "MySQL", lambda: sock.exists() and sql("SELECT 1") == "1")
    password = secrets.token_hex(16)
    sql((ROOT / "create_icat_instance.sql").read_text() + f"""
        CREATE USER 'analyst'@'127.0.0.1' IDENTIFIED BY '{password}';
        GRANT SELECT, INSERT, UPDATE, DELETE ON icat.* TO 'analyst'@'127.0.0.1';
    """)

    return db_port, password, sql


def start_stack(stack, work):
    db_port, password, sql = start_mysql(stack, work)
    web_port = free_port()
    api = f"http://127.0.0.1:{web_port}"
    config = Template((HERE / "config.yaml").read_text()).substitute(
        db_port=db_port, password=password, web_port=web_port)
    (work / "config.yaml").write_text(config)
    shutil.copy(HERE / "contest.ndjson", work)
    app = stack.enter_context(service(work, [KATALYZER, "--config", "config.yaml"]))
    wait_for(app, "final standings and persisted commentary", lambda: (
        len(get(api + "/scoreboard")) == 2
        and sql("SELECT COUNT(*) FROM icat.entries WHERE user='katalyzer' "
                "AND submission_id=103") != "0"
    ))

    # PHP resolves config.yaml relative to its own files. Keep the checkout untouched.
    www = work / "icat"
    shutil.copytree(ROOT / "www", www, ignore=shutil.ignore_patterns("katalyze", "contest"))
    (www / "katalyze").symlink_to(ROOT / "katalyze/src/main/resources")
    (work / "spyc").symlink_to(ROOT / "spyc")
    public = work / "public"
    public.mkdir()
    (public / "icat").symlink_to(www)
    address = f"127.0.0.1:{free_port()}"
    php = stack.enter_context(service(work, [
        "php", "-d", "display_errors=0", "-d", f"session.save_path={work}",
        "-S", address, "-t", public, HERE / "router.php",
    ], KATALYZER_URL=api))
    ui = f"http://{address}/icat/"
    wait_for(php, "iCAT", lambda: get(ui + "common_data.php")["contest"]["id"] == "practice")
    return api, ui, sql


class ContestTest(unittest.TestCase):
    def test_contest(self):
        with tempfile.TemporaryDirectory(prefix="icat-") as folder, ExitStack() as stack:
            api, ui, sql = start_stack(stack, Path(folder))
            self.check_database(api, sql)

            playwright = stack.enter_context(sync_playwright())
            browser = playwright.chromium.launch(executable_path=os.getenv("E2E_CHROME"))
            stack.callback(browser.close)
            page = browser.new_page()
            errors = []
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.on("response", lambda r: errors.append(f"{r.status} {r.url}") if r.status >= 400 else None)
            page.on("dialog", lambda dialog: dialog.accept())
            page.goto(ui + "overview.php")
            self.check_commentary(page, api + "/api/contests/contest")
            self.check_scoreboard(page)
            self.check_problem_and_team(page)
            self.assertEqual(errors, [])

    def check_database(self, api, sql):
        submissions = sql("SELECT submission_id,team_id,problem_id,result,contest_time "
                          "FROM icat.submissions ORDER BY submission_id")
        self.assertEqual(submissions.splitlines(), [
            "101\t1\tA\tWA\t3", "102\t2\tA\tAC\t7", "103\t1\tA\tAC\t12",
        ])
        # Supply only the optional Code Analyzer input. Katalyzer owns all contest data.
        sql("""
            USE icat;
            INSERT INTO file_to_problem (team_id, path, problem_id, lang_id)
                VALUES (2, 'A.cpp', 'A', 'cpp');
            INSERT INTO edit_activity (team_id, path, modify_timestamp, modify_time,
                                       line_count, file_size_bytes, lines_changed, git_tag)
                SELECT 2, 'A.cpp', start_time + 360, 6, 20, 400, 20, 'snapshot'
                FROM contests WHERE id = 'practice';
        """)
        self.assertEqual(get(api + "/edit_activity/2"), {"A": 6})

    def check_commentary(self, page, contest):
        first = page.locator("#high_priority_feed .feed_row").filter(has_text="first team to solve")
        expect(first).to_have_count(1)
        expect(first.locator('a[href="team.php?team_id=2"]')).to_have_text("South")
        expect(first.locator('a[href="problem.php?problem_id=A"]')).to_have_text("A")

        # Keep the real NDJSON connection open across the analyst's submission.
        with urlopen(contest + "/event-feed", timeout=12) as feed:
            self.assertEqual(feed.headers.get_content_type(), "application/x-ndjson")
            page.locator('input[name="user"]').fill("reporter")
            page.locator("#txtEntry").fill("Watch #t2 on #pA")
            with page.expect_response("**/insert_entry.php?*") as posted:
                page.get_by_role("button", name="Add entry").click()
            self.assertEqual(posted.value.text().strip(), "okay")
            for line in feed:
                if not line.strip():
                    continue
                event = json.loads(line)
                self.assertEqual(event["type"], "commentary")
                if "human" in event["data"]["tags"]:
                    break
            else:
                self.fail("Feed closed before publishing the analyst note")

        note = event["data"]
        self.assertEqual(note["message"], "Watch {team:2} on {problem:bridges}")
        self.assertEqual(event["id"], note["id"])
        self.assertEqual(get(contest + "/commentary/" + note["id"]), note)
        messages = get(contest + "/commentary")
        self.assertEqual([m for m in messages if "human" in m["tags"]], [note])
        solves = [m for m in messages if "first team to solve" in m["message"]]
        self.assertEqual([m["submission_ids"] for m in solves], [["102"]])
        self.assertTrue(any("rejected" in m["tags"] and m["submission_ids"] == ["101"]
                            for m in messages))
        expect(page.locator("#analyst_entries_feed .feed_row")).to_contain_text(
            "Watch South (#t2) on A", timeout=15000)

    def check_scoreboard(self, page):
        page.get_by_role("link", name="Scoreboard").click()
        rows = page.locator("tr.scoreRow")
        expect(rows).to_have_count(2)
        for index, (name, penalty, attempts) in enumerate([
            ("South University", "7", "1 (7)"), ("North University", "32", "2 (32)")
        ]):
            row = rows.nth(index)
            self.assertEqual(row.locator("td").all_text_contents()[:4],
                             [str(index + 1), name, "1", penalty])
            expect(row.locator(".problemSolved")).to_have_text(attempts)

    def check_problem_and_team(self, page):
        page.locator('th a[href="problem.php?problem_id=A"]').click()
        expect(page.locator("h1")).to_contain_text("Bridges")
        stats = page.locator("#problem_statistics")
        expect(stats).to_contain_text("Total submissions: 3")
        expect(stats).to_contain_text("Teams solved: 2")
        expect(stats).to_contain_text("teams with 1 edit: 1")
        submissions = page.locator("#submission_feed_container")
        expect(submissions.locator(".kattis_result_accepted")).to_have_count(2)
        expect(submissions.locator(".kattis_result_not_accepted")).to_have_text("Wrong Answer")
        watch = page.locator("#entries_feed_container .feed_row").filter(has_text="Watch South")
        watch.get_by_role("link", name="South").click(timeout=5000)
        expect(page.locator("#schoolname")).to_contain_text("South University")
        expect(page.locator("#submissions_feed_container .feed_row")).to_have_count(1)
        expect(page.locator("#entries_feed_container")).to_contain_text("Watch South")
        expect(page.locator("#edit_activity_feed_container")).to_contain_text("A.cpp")
        expect(page.locator("tr.scoreRow")).to_have_count(1)


if __name__ == "__main__":
    unittest.main()
