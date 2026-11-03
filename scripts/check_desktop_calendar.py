"""Check actual-model generic and contact-targeted browser calendar drafts.

The existing database is read only to this checker. The live API creates editable
local drafts only; nothing is sent, uploaded, imported, or saved to a calendar.
Checks every starting card and vector for unintended writes, regardless of count.
"""
from __future__ import annotations

import argparse
from datetime import datetime
import hashlib
import json
from pathlib import Path
import sys
import time
import traceback
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit

from check_desktop_live import EMAIL, GEMMA_SHA, KST, LiveCheck, require


class CalendarCheck(LiveCheck):
    def calendar_action(self, result, *, hour, attendees):
        action = self.action(result, "calendar")
        require(isinstance(action.get("title"), str) and action["title"].strip(), "Calendar title is empty")
        start, end = action.get("startMillis"), action.get("endMillis")
        require(type(start) is int and type(end) is int, "Calendar times must be integer milliseconds")
        expected = datetime(2026, 11, 10, hour, 0, tzinfo=KST)
        require(datetime.fromtimestamp(start / 1000, KST) == expected,
                f"Requested start time changed: expected {expected.isoformat()}, action={action}")
        require(end - start == 30 * 60 * 1000, f"Requested 30-minute duration changed: {action}")
        require(action.get("attendees") == attendees,
                f"Calendar attendee scope changed: expected {attendees!r}, action={action}")
        self.record("calendar_assertions", expectedStart=expected.isoformat(), expectedDurationMinutes=30,
                    expectedAttendees=attendees, actual=action, externallySubmitted=False)

    def run(self):
        with self.step("required_actual_models_browser_mode_and_database"):
            deadline = time.monotonic() + self.args.wait_seconds
            while True:
                try:
                    status = self.api("/api/status")
                    break
                except URLError as error:
                    if isinstance(error, HTTPError) or time.monotonic() >= deadline:
                        raise
                    time.sleep(2)
            self.record("status", value=status)
            require(status.get("browserMode") is True and status.get("mode") == "browser", "Actual browser mode is required")
            require(status.get("model", {}).get("sha256") == GEMMA_SHA
                    and status["model"].get("identifiedBy") == "KNOWN_ARTIFACT_VERIFIED",
                    "Actual SHA-verified deployment Gemma is required")
            require("ONNX" in status.get("embedder", ""), "Actual ONNX embedding runtime is required")
            require("calendar_compose" in status.get("capabilities", []), "Browser calendar compose capability is missing")
            require(Path(status["db"]).resolve() == self.args.db.resolve(), "Server is using a different database")
            self.start_cards = self.cards()
            require(bool(self.start_cards) and status["cards"] == len(self.start_cards), "Database/status count mismatch")
            require(self.args.target_id in self.start_cards, "Selected target does not exist")
            self.target = self.start_cards[self.args.target_id]
            require(self.target["name"] and EMAIL.fullmatch(self.target["email"]), "Target needs a usable name and email")
            self.start_fingerprint = self.fingerprint(self.start_cards)
            self.record("all_data_snapshot", value=self.start_fingerprint)
            self.record("target", id=self.args.target_id, name=self.target["name"], email=self.target["email"])

        with self.step("reset_and_prime_selected_target_with_exact_email_lookup"):
            require(self.api("/api/reset", method="POST").get("ok") is True, "Fresh session reset failed")
            self.turn(self.target["name"] + "씨 이메일은?", required=("get_contact",),
                      exact_ids=[self.args.target_id], contains=(self.target["email"],))

        with self.step("generic_calendar_has_no_unrequested_attendees"):
            result = self.turn("2026년 11월 10일 오후 3시에 30분 동안 팀 미팅 일정 만들어줘",
                               required=("create_calendar_event",), exact_ids=[])
            require(set(result["tools"]).issubset({"get_current_datetime", "create_calendar_event"}),
                    f"Generic calendar request unexpectedly looked up a contact: {result['tools']}")
            self.calendar_action(result, hour=15, attendees=[])

        with self.step("explicit_anaphoric_calendar_uses_fresh_target_lookup"):
            result = self.turn("그 사람과 2026년 11월 10일 오후 4시에 30분 동안 미팅 일정 만들어줘",
                               required=("get_contact", "create_calendar_event"), exact_ids=[self.args.target_id])
            gets = [json.loads(argument.split(" ", 1)[1]) for argument in result.get("toolArguments", [])
                    if argument.startswith("get_contact ")]
            require(gets and all(call.get("card_id") == self.args.target_id for call in gets),
                    "Calendar fetched a different contact")
            require(any(call.get("purpose") == "calendar" for call in gets),
                    "The same live turn must fetch the selected target with purpose=calendar")
            self.calendar_action(result, hour=16, attendees=[self.target["email"]])

        with self.step("every_existing_card_and_vector_remains_unchanged"):
            require(set(self.cards()) == set(self.start_cards), "Calendar checks added or removed a contact")
            after = self.fingerprint(self.start_cards)
            require(after == self.start_fingerprint, "Calendar checks changed an existing card or embedding")
            require(self.api("/api/status")["cards"] == len(self.start_cards), "Final status count changed")
            self.record("all_data_snapshot_final", value=after)


def main():
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", required=True)
    parser.add_argument("--db", required=True, type=Path)
    parser.add_argument("--target-id", required=True)
    parser.add_argument("--log", required=True, type=Path)
    parser.add_argument("--timeout", type=float, default=300)
    parser.add_argument("--wait-seconds", type=float, default=300)
    args = parser.parse_args()
    parsed = urlsplit(args.url)
    require(parsed.scheme == "http" and parsed.hostname in ("127.0.0.1", "localhost", "::1")
            and parsed.path in ("", "/") and not parsed.query and not parsed.fragment,
            "Use only the local browser server origin")
    require(args.db.is_file(), "The explicitly selected existing database must exist")
    require(args.log.resolve() != args.db.resolve(), "Log cannot overwrite the database")
    require(args.timeout > 0 and args.wait_seconds >= 0, "Invalid timeout")
    args.log.parent.mkdir(parents=True, exist_ok=True)
    check = CalendarCheck(args)
    try:
        check.run()
    except Exception as error:
        check.record("summary", passed=False, seconds=round(time.monotonic() - check.started, 3),
                     completedSteps=check.completed, reusedSteps=[], targetId=args.target_id,
                     error=str(error), traceback=traceback.format_exc(), externallySubmitted=False,
                     boundary="Only completed fresh steps are verified; a later failed branch is not a pass")
        print(f"FAIL: {error}\nEvidence: {args.log}", file=sys.stderr, flush=True)
        return 1
    else:
        check.record("summary", passed=True, seconds=round(time.monotonic() - check.started, 3),
                     completedSteps=check.completed, reusedSteps=[], targetId=args.target_id,
                     boundary="Fresh actual-model email lookup plus generic and explicitly targeted calendar drafts; no calendar import/submission",
                     externallySubmitted=False, androidVerified=False,
                     checkerSha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest())
        print(f"PASS: {len(check.completed)} fresh calendar boundaries; all original cards/vectors unchanged", flush=True)
        return 0
    finally:
        check.log.close()


if __name__ == "__main__":
    raise SystemExit(main())
