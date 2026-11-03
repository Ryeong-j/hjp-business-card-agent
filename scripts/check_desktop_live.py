"""Verify the browser live API with actual models and an isolated 1,000-card database.

This focused integration check creates one card and edits only that card. It never
submits mail/SMS/calendar data to an external app or service and never deletes data.
Point the server's HJP_DESKTOP_DB at a disposable backup named *isolated*, *test*,
*check*, or verification.db before starting. A failed run retains its evidence DB;
use a fresh backup for another complete run. Required-model failures stop the run.
"""
from __future__ import annotations

import argparse
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
import re
import sqlite3
import sys
import time
import traceback
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import Request, urlopen


GEMMA_SHA = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c"
KST = timezone(timedelta(hours=9))
EMAIL = re.compile(r"^[^\s@]+@[^\s@]+\.[^\s@]+$")
FIELDS = (
    "id", "name", "nameEn", "company", "title", "department", "industry", "location",
    "phone", "mobile", "email", "address", "website", "memo", "tags", "updatedAt",
)
DB_FIELDS = {"nameEn": "name_en", "tags": "tags_json", "updatedAt": "updated_at"}


def require(condition, message):
    if not condition:
        raise AssertionError(message)


class LiveCheck:
    def __init__(self, args):
        self.args = args
        self.url = args.url.rstrip("/")
        self.log = args.log.open("w", encoding="utf-8")
        self.completed = []
        self.reused = []
        self.created_id = None
        self.started = time.monotonic()
        self.confirmation_ids = set()

    def record(self, event, **values):
        self.log.write(json.dumps({"type": event, **values}, ensure_ascii=False) + "\n")
        self.log.flush()

    @contextmanager
    def step(self, name):
        started = time.monotonic()
        self.record("step_start", step=name)
        try:
            yield
        except Exception as error:
            self.record("step_failed", step=name, seconds=round(time.monotonic() - started, 3),
                        error=str(error), exception=type(error).__name__)
            raise
        self.completed.append(name)
        elapsed = round(time.monotonic() - started, 3)
        self.record("step_passed", step=name, seconds=elapsed)
        print(f"PASS {name} ({elapsed}s)", flush=True)

    def api(self, path, data=None, *, raw=None, method=None, expected_status=200):
        if raw is not None:
            payload, content_type = raw, "application/octet-stream"
        elif data is not None:
            payload, content_type = json.dumps(data, ensure_ascii=False).encode(), "application/json"
        else:
            payload, content_type = None, "application/json"
        request = Request(self.url + path, data=payload,
                          headers={"Content-Type": content_type}, method=method)
        try:
            with urlopen(request, timeout=self.args.timeout) as response:
                status, value = response.status, json.load(response)
        except HTTPError as error:
            try:
                value = json.loads(error.read())
            except (ValueError, UnicodeError):
                value = {"error": str(error)}
            status = error.code
            if expected_status == 200:
                raise RuntimeError(f"{path}: HTTP {status}: {value}") from error
        if expected_status == "rejection":
            require(status in (400, 401, 403, 409, 422), f"Unsafe API operation not rejected: {status}: {value}")
            require(bool(value.get("error")), f"Rejected operation lacks an explicit error: {value}")
        else:
            require(status == expected_status, f"{path}: unexpected status {status}: {value}")
            require("error" not in value, f"{path}: {value}")
        return value

    def connect(self):
        return sqlite3.connect(self.args.db.resolve().as_uri() + "?mode=ro", uri=True, timeout=10)

    def cards(self):
        with self.connect() as connection:
            connection.row_factory = sqlite3.Row
            return {row["id"]: dict(row) for row in connection.execute("SELECT * FROM business_cards ORDER BY id")}

    def vectors(self, card_id):
        with self.connect() as connection:
            connection.row_factory = sqlite3.Row
            result = []
            for row in connection.execute("SELECT * FROM card_embeddings WHERE card_id = ? ORDER BY model_name", (card_id,)):
                item = dict(row)
                blob = item.pop("vector_blob")
                item.update(bytes=len(blob), vectorSha256=hashlib.sha256(blob).hexdigest())
                result.append(item)
            return result

    def fingerprint(self, card_ids):
        """Protect every original row/vector; only the newly created card may change."""
        ids = set(card_ids)
        with self.connect() as connection:
            connection.row_factory = sqlite3.Row
            rows = [dict(row) for row in connection.execute("SELECT * FROM business_cards ORDER BY id") if row["id"] in ids]
            vectors = []
            for row in connection.execute("SELECT * FROM card_embeddings ORDER BY card_id, model_name"):
                if row["card_id"] in ids:
                    item = dict(row)
                    item["vector_blob"] = hashlib.sha256(item["vector_blob"]).hexdigest()
                    vectors.append(item)
        payload = json.dumps({"cards": rows, "vectors": vectors}, ensure_ascii=False, sort_keys=True).encode()
        return {"cards": len(rows), "vectors": len(vectors), "sha256": hashlib.sha256(payload).hexdigest()}

    def assert_vector(self, card_id, previous=None):
        vectors = self.vectors(card_id)
        require(bool(vectors), f"No persisted embedding for {card_id}")
        require(all(v["dimension"] == 768 and v["bytes"] == 3072 and v["source_text_hash"] for v in vectors),
                f"Actual 768D vectors are required: {vectors}")
        if previous is not None:
            require({v["source_text_hash"] for v in vectors} != {v["source_text_hash"] for v in previous},
                    "Card changed without refreshing its embedding source hash")
            require({v["vectorSha256"] for v in vectors} != {v["vectorSha256"] for v in previous},
                    "Card changed without persisting a newly inferred vector")
        self.record("embeddings", cardId=card_id, value=vectors)
        return vectors

    def assert_card(self, expected):
        actual = self.api("/api/card?" + urlencode({"id": expected["id"]}))["card"]
        db = self.cards()[expected["id"]]
        for field in FIELDS:
            require(field in actual, f"Card response is missing {field}")
            if field == "updatedAt":
                require(bool(actual[field]) and bool(db["updated_at"]), "A committed timestamp is required")
                continue
            require(actual[field] == expected[field], f"API field {field}: {actual[field]!r} != {expected[field]!r}")
            persisted = db[DB_FIELDS.get(field, field)]
            if field == "tags":
                persisted = json.loads(persisted)
            require(persisted == expected[field], f"Persisted field {field}: {persisted!r} != {expected[field]!r}")
        self.record("card_snapshot", cardId=expected["id"], value=actual)
        return actual

    def turn(self, question, *, required=(), exact_ids=None, contains=(), approval=None, proposed_value=None):
        events, confirmations = [], []
        endpoint = self.url + "/api/turn?" + urlencode({"text": question})
        started = time.monotonic()
        with urlopen(endpoint, timeout=self.args.timeout) as response:
            require(response.headers.get_content_type() == "text/event-stream", "Agent must use SSE")
            for line in response:
                require(time.monotonic() - started <= self.args.timeout, "Agent turn exceeded its timeout")
                if not line.startswith(b"data:"):
                    continue
                event = json.loads(line[5:].lstrip())
                events.append(event)
                self.record("event", question=question, value=event)
                if event.get("type") == "confirmation":
                    require(approval is not None, "Unexpected modification confirmation")
                    opaque = event.get("id")
                    prompt = event.get("prompt", "")
                    require(bool(opaque) and opaque not in self.confirmation_ids, "Confirmation IDs must be unique")
                    require(self.created_card["name"] in prompt and proposed_value in prompt,
                            f"Confirmation must show its target and proposed change: {prompt}")
                    require(self.cards()[self.created_id]["memo"] == self.created_card["memo"],
                            "Modification persisted before confirmation")
                    require(self.vectors(self.created_id) == self.before_confirmation_vectors,
                            "Embedding changed before confirmation")
                    self.confirmation_ids.add(opaque)
                    confirmations.append(opaque)
                    require(self.api("/api/confirm", {"id": opaque, "approved": approval}).get("ok") is True,
                            "Separate confirmation response failed or deadlocked")
        done_events = [event for event in events if event.get("type") == "done"]
        require(len(done_events) == 1, "Every stream must finish with exactly one done event")
        done = done_events[0]
        require(all(key in done for key in ("failed", "tools", "cardIds", "actions", "drafts", "answer")),
                f"Incomplete browser turn result: {done}")
        require("SIMULATED" not in json.dumps(done, ensure_ascii=False), "Browser compose actions must not be simulated")
        # Refusal is expected only for the one deliberately denied modification.
        if approval is False:
            require(re.search(r"취소|거절|승인.*않|확인.*거부", done["answer"]),
                    f"Denied modification did not report a clear cancellation: {done}")
            require("실행 실패" not in done["answer"], "An inference/runtime failure is not a successful denial")
        else:
            require(done["failed"] is False, f"Required model/tool execution failed: {done}")
            require(not any(e.get("type") == "userError" for e in events), "A tool/model error was reported")
        require(set(required).issubset(done["tools"]), f"Missing required tools {required}: {done}")
        if exact_ids is not None:
            require(done["cardIds"] == exact_ids, f"Wrong conversation target: {done['cardIds']} != {exact_ids}")
        for value in contains:
            require(value in done["answer"], f"Answer missing current DB value {value!r}: {done['answer']}")
        if approval is not None:
            require(len(confirmations) == 1, "Modification must require one browser confirmation")
        return done

    def reuse_seeded_step(self, status):
        """Reuse actual successful search evidence only when its inputs still match.

        Reuse is intentionally limited to this one read-only step. It does not
        fabricate turn results, replay old events as new results, or turn a failed
        earlier full run into a pass. Subsequent OCR/save/compose/update checks
        still execute against the live server using actual required models.
        """
        path = self.args.reuse_seeded_log.resolve()
        raw = path.read_bytes()
        evidence = [json.loads(line) for line in raw.decode("utf-8-sig").splitlines() if line.strip()]
        step = "seeded_surname_selection_and_target_switch"
        passed = [item for item in evidence if item.get("type") == "step_passed" and item.get("step") == step]
        old_status = [item["value"] for item in evidence if item.get("type") == "status"]
        old_seed = [item["value"] for item in evidence if item.get("type") == "seed_snapshot"]
        require(len(passed) == len(old_status) == len(old_seed) == 1,
                "Reuse requires one actual passed seeded step, model status and original seed snapshot")
        original = old_status[0]
        require(original.get("browserMode") is True and original.get("mode") == "browser",
                "Previous evidence was not produced by the browser server")
        require(original.get("model", {}).get("sha256") == status["model"]["sha256"] == GEMMA_SHA,
                "Previous and current evidence must use the same SHA-verified actual Gemma")
        require("ONNX" in original.get("embedder", "") and original["embedder"] == status["embedder"],
                "Previous and current actual embedding configuration differs")
        require(Path(original["db"]).resolve() == self.args.db.resolve() == Path(status["db"]).resolve(),
                "Previous evidence belongs to a different database")
        require(original.get("cards") == 1000 and old_seed[0] == self.seed_fingerprint,
                "The current 1,000-card/vector fingerprint differs from the earlier successful run")
        questions = ("김씨 찾아줘", "첫 번째 사람 연락처", self.seed["T002"]["name"] + "씨 전화번호")
        for question in questions:
            turns = [item["value"] for item in evidence if item.get("type") == "event"
                     and item.get("question") == question and item.get("value", {}).get("type") == "done"]
            require(len(turns) == 1 and turns[0].get("failed") is False,
                    f"Previous log lacks one completed actual successful turn: {question}")
            require("SIMULATED" not in json.dumps(turns[0], ensure_ascii=False),
                    "Previous seeded evidence used a simulated browser result")
        require(self.api("/api/reset", method="POST").get("ok") is True, "Fresh server session reset failed")
        reused = {"step": step, "sourceLog": str(path), "sourceSha256": hashlib.sha256(raw).hexdigest(),
                  "previousSeconds": passed[0]["seconds"], "actualTurnsReused": len(questions),
                  "reason": "Prior actual-model pass; same browser mode, Gemma SHA, ONNX configuration, database and complete seed/vector fingerprint"}
        self.reused.append(reused)
        self.record("step_reused", **reused)
        print(f"REUSED {step}: {len(questions)} earlier actual turns; inputs/fingerprint match", flush=True)

    def run(self):
        if self.args.resume_actions_log:
            self.run_resume_actions()
            return
        with self.step("required_model_and_isolated_browser_database"):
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
            require(Path(status["db"]).resolve() == self.args.db.resolve(), "Server is not using the selected isolated DB")
            require(status.get("browserMode") is True and status.get("mode") == "browser", "Browser compose mode is required")
            require(status["model"].get("sha256") == GEMMA_SHA, "Actual SHA-verified deployment Gemma is required")
            require("ONNX" in status["embedder"], "Actual ONNX embedding inference is required")
            capabilities = set(status.get("capabilities", []))
            expected = {"ocr", "cards", "search", "multiturn", "card_update_confirmation",
                        "email_compose", "sms_compose", "calendar_compose"}
            require(expected.issubset(capabilities), f"Missing browser capabilities: {expected - capabilities}")
            self.seed = self.cards()
            require(status["cards"] == 1000 and len(self.seed) == 1000,
                    "Use a fresh isolated backup of the original 1,000-card database")
            require("T002" in self.seed, "The representative seeded contact is required")
            self.seed_fingerprint = self.fingerprint(self.seed)
            self.record("seed_snapshot", value=self.seed_fingerprint)

        with self.step("list_pagination_sort_and_detail"):
            first = self.api("/api/cards?sort=recent&offset=0&limit=30")
            second = self.api("/api/cards?sort=recent&offset=30&limit=30")
            for offset, value in ((0, first), (30, second)):
                require(value["total"] == value["filteredTotal"] == 1000 and len(value["cards"]) == 30,
                        f"Incorrect list count: {value}")
                require(value["offset"] == offset and value["limit"] == 30, "Pagination metadata is incorrect")
            require(not ({c["id"] for c in first["cards"]} & {c["id"] for c in second["cards"]}),
                    "Pagination repeats contacts")
            for sort in ("name", "company"):
                cards = self.api("/api/cards?" + urlencode({"sort": sort, "limit": 30}))["cards"]
                keys = [c[sort].lower() for c in cards]
                require(keys == sorted(keys), f"{sort} ordering is incorrect")
            detail = self.api("/api/card?id=T002")["card"]
            require(detail["name"] == self.seed["T002"]["name"] and detail["email"] == self.seed["T002"]["email"],
                    "Detail page does not read the selected current contact")

        if self.args.reuse_seeded_log:
            with self.step("validate_reused_seeded_evidence"):
                self.reuse_seeded_step(status)
        else:
            with self.step("seeded_surname_selection_and_target_switch"):
                require(self.api("/api/reset", method="POST").get("ok") is True, "Session reset failed")
                result = self.turn("김씨 찾아줘", required=("search_contacts",))
                ids = result["cardIds"]
                require(bool(ids) and all(self.seed[cid]["name"].startswith("김") for cid in ids),
                        f"Surname lookup returned unrelated contacts: {ids}")
                self.turn("첫 번째 사람 연락처", required=("get_contact",), exact_ids=[ids[0]])
                target = self.seed["T002"]
                self.turn(target["name"] + "씨 전화번호", required=("get_contact",), exact_ids=["T002"],
                          contains=(target["phone"],))

        with self.step("actual_ocr_preview_does_not_save"):
            before = self.fingerprint(self.seed)
            self.ocr = self.api("/api/ocr?save=false", raw=self.args.image.read_bytes())
            self.record("ocr", value=self.ocr)
            require(self.ocr.get("regions") and self.ocr.get("fields") and self.ocr.get("ocrMs", -1) >= 0,
                    "Actual OCR/KIE did not return usable recognized regions/fields")
            require(not self.ocr.get("savedCardId") and self.ocr["cards"] == 1000 and len(self.cards()) == 1000,
                    "Preview unexpectedly committed a card")
            require(self.fingerprint(self.seed) == before, "Preview changed existing cards or embeddings")
            card = {field: self.ocr["card"].get(field, [] if field == "tags" else "") for field in FIELDS}
            require(card["name"] and card["company"] and EMAIL.fullmatch(card["email"]),
                    "The approved demo image must yield a name, company and usable email")
            require(not any(row["name"] == card["name"] for row in self.seed.values()),
                    "Use a demo image with a unique contact name for unambiguous multi-turn checks")
            require(isinstance(card["tags"], list), "OCR tags must use the editable-card array contract")
            card.update(id="", memo="브라우저라이브검증초기", tags=["브라우저검증", "시연명함"])

        with self.step("explicit_card_save_and_persisted_768d_embedding"):
            self.api("/api/card", {"card": card, "confirmed": False}, expected_status="rejection")
            require(len(self.cards()) == 1000, "Unconfirmed card creation changed the database")
            saved = self.api("/api/card", {"card": card, "confirmed": True})
            self.created_id = saved["card"]["id"]
            require(self.created_id not in self.seed and saved["cards"] == 1001, "Exactly one new card must be saved")
            card["id"] = self.created_id
            self.created_card = self.assert_card(card)
            self.assert_vector(self.created_id)
            require(len(self.cards()) == 1001, "Card count changed unexpectedly")

        with self.step("direct_api_update_requires_confirmation"):
            before_card = self.cards()[self.created_id]
            before_vectors = self.vectors(self.created_id)
            edited = dict(self.created_card, memo="브라우저라이브검증수정")
            self.api("/api/card", {"card": edited, "confirmed": False}, expected_status="rejection")
            require(self.cards()[self.created_id] == before_card and self.vectors(self.created_id) == before_vectors,
                    "Unconfirmed card update changed the card or embedding")
            response = self.api("/api/card", {"card": edited, "confirmed": True})
            require(response["cards"] == 1001, "Editing inserted another card")
            self.created_card = self.assert_card(edited)
            self.assert_vector(self.created_id, previous=before_vectors)

        with self.step("new_card_list_filter_and_exact_agent_search"):
            listed = self.api("/api/cards?" + urlencode({"q": card["name"], "sort": "name", "limit": 30}))
            require(listed["total"] == 1001 and listed["filteredTotal"] == 1
                    and [c["id"] for c in listed["cards"]] == [self.created_id], "New card is missing from list search")
            self.turn(card["name"] + " 명함 찾아줘", required=("search_contacts",), exact_ids=[self.created_id])

        with self.step("current_target_company_and_email_followups"):
            self.turn("그 사람 회사는?", required=("get_contact",), exact_ids=[self.created_id],
                      contains=(card["company"],))
            self.turn("그 사람 이메일은?", required=("get_contact",), exact_ids=[self.created_id],
                      contains=(card["email"],))

        proposed = "브라우저확인완료"
        question = "그 사람 메모를 " + proposed + "로 수정해줘"
        with self.step("agent_update_denied_keeps_card_and_embedding"):
            self.before_confirmation_vectors = self.vectors(self.created_id)
            before_card = self.cards()[self.created_id]
            self.turn(question, approval=False, proposed_value=proposed)
            require(self.cards()[self.created_id] == before_card
                    and self.vectors(self.created_id) == self.before_confirmation_vectors,
                    "Denying confirmation modified the card or embedding")

        with self.step("agent_update_approved_refreshes_embedding"):
            self.before_confirmation_vectors = self.vectors(self.created_id)
            self.turn(question, required=("update_business_card",),
                      approval=True, proposed_value=proposed)
            self.created_card = self.assert_card(dict(self.created_card, memo=proposed))
            self.assert_vector(self.created_id, previous=self.before_confirmation_vectors)

        self.check_compose_actions(card)
        self.check_seed_final()

    def check_compose_actions(self, card):
        self.action_start_vectors = self.vectors(self.created_id)
        with self.step("actual_email_draft_for_current_target"):
            result = self.turn("그 사람에게 오늘 미팅에 감사하다는 메일 작성해줘", required=("open_compose",))
            action = self.action(result, "email")
            require(action["to"] == [card["email"]] and EMAIL.fullmatch(action["to"][0]), "Email recipient is incorrect")
            require(action.get("subject", "").strip() and action.get("body", "").strip(), "Generated mail is empty")

        with self.step("actual_sms_draft_for_current_target"):
            number = card["mobile"] or card["phone"]
            require(len(re.sub(r"\D", "", number)) >= 9, "Demo image must yield a usable telephone number")
            result = self.turn("그 사람에게 안녕하세요라고 문자 작성해줘", required=("open_compose",))
            action = self.action(result, "sms")
            require(len(action["to"]) == 1 and re.sub(r"\D", "", action["to"][0]) == re.sub(r"\D", "", number),
                    "SMS recipient is incorrect")
            require("안녕하세요" in action.get("body", ""), "Requested SMS content is missing")

        with self.step("calendar_compose_preserves_requested_time_and_duration"):
            result = self.turn("2026년 11월 10일 오후 3시에 30분 동안 팀 미팅 일정 만들어줘",
                               required=("create_calendar_event",), exact_ids=[])
            require("get_contact" not in result["tools"],
                    "Generic calendar request must not fetch an unrequested contact")
            action = self.action(result, "calendar")
            require(action.get("title", "").strip(), "Calendar title is empty")
            start, end = action["startMillis"], action["endMillis"]
            require(isinstance(start, int) and isinstance(end, int), "Calendar times must be integer milliseconds")
            require(datetime.fromtimestamp(start / 1000, KST) == datetime(2026, 11, 10, 15, 0, tzinfo=KST),
                    f"Calendar start does not match the requested Korean local time: {action}")
            require(end - start == 30 * 60 * 1000, f"Requested 30-minute duration changed: {action}")
            require(action.get("attendees") == [], "Generic calendar request must not add a remembered contact as an attendee")

    def check_seed_final(self):
        with self.step("seed_data_unchanged_and_one_new_card_retained"):
            require(self.fingerprint(self.seed) == self.seed_fingerprint, "Original cards or embeddings changed")
            require(len(self.cards()) == 1001 and self.api("/api/status")["cards"] == 1001, "Final card count is incorrect")
            final_card = self.assert_card(self.created_card)
            require(final_card["updatedAt"] == self.created_card["updatedAt"], "Compose actions unexpectedly updated the card")
            require(self.vectors(self.created_id) == self.action_start_vectors,
                    "Compose actions unexpectedly changed the registered card embedding")
            self.record("seed_snapshot_final", value=self.fingerprint(self.seed))

    def run_resume_actions(self):
        """Resume only after previously verified OCR/save/update/email boundaries.

        A live-model search and email generation are deliberately repeated here:
        they recreate the email-to-SMS session transition that previously failed.
        No prior turn is injected into the running agent or represented as fresh.
        """
        source = self.args.resume_actions_log.resolve()
        raw = source.read_bytes()
        evidence = [json.loads(line) for line in raw.decode("utf-8-sig").splitlines() if line.strip()]
        passed = {item["step"]: item for item in evidence if item.get("type") == "step_passed"}
        required = {
            "required_model_and_isolated_browser_database", "list_pagination_sort_and_detail",
            "actual_ocr_preview_does_not_save", "explicit_card_save_and_persisted_768d_embedding",
            "direct_api_update_requires_confirmation", "new_card_list_filter_and_exact_agent_search",
            "current_target_company_and_email_followups", "agent_update_denied_keeps_card_and_embedding",
            "agent_update_approved_refreshes_embedding", "actual_email_draft_for_current_target",
        }
        require(required.issubset(passed), f"Previous run has not passed required boundaries: {required - passed.keys()}")
        statuses = [item["value"] for item in evidence if item.get("type") == "status"]
        snapshots = [item["value"] for item in evidence if item.get("type") == "seed_snapshot"]
        summaries = [item for item in evidence if item.get("type") == "summary"]
        require(len(statuses) == len(snapshots) == len(summaries) == 1,
                "Resume requires an unambiguous prior status, seed snapshot and summary")
        original, summary = statuses[0], summaries[0]
        self.created_id = summary.get("createdCardId")
        require(isinstance(self.created_id, str) and self.created_id, "Prior run did not create a verified card")
        require(required.issubset(summary.get("completedSteps", [])), "Prior summary contradicts its passed steps")

        with self.step("resume_verify_required_models_database_and_prior_state"):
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
            require(original.get("browserMode") is True and original.get("mode") == "browser"
                    and status.get("browserMode") is True and status.get("mode") == "browser",
                    "Both runs must use actual browser mode")
            require(original.get("model", {}).get("sha256") == status.get("model", {}).get("sha256") == GEMMA_SHA,
                    "Both runs require the same SHA-verified actual Gemma")
            require(original["model"].get("identifiedBy") == status["model"].get("identifiedBy") == "KNOWN_ARTIFACT_VERIFIED",
                    "The deployed artifact must actually be verified in both runs")
            require("ONNX" in original.get("embedder", "") and original["embedder"] == status["embedder"],
                    "Actual ONNX embedding configuration changed")
            require(Path(original["db"]).resolve() == self.args.db.resolve() == Path(status["db"]).resolve(),
                    "Resume is pointing at a different database")
            require(original.get("cards") == 1000 and status["cards"] == 1001,
                    "Resume requires the original seed plus precisely one newly registered card")
            current = self.cards()
            require(len(current) == 1001 and self.created_id in current, "The previously registered card is missing")
            self.seed = {card_id: row for card_id, row in current.items() if card_id != self.created_id}
            self.seed_fingerprint = self.fingerprint(self.seed)
            require(self.seed_fingerprint == snapshots[0] and self.seed_fingerprint["cards"] == 1000,
                    "Original seed cards/vectors changed since the successful boundaries")
            self.record("seed_snapshot", value=self.seed_fingerprint)

            vectors = [item["value"] for item in evidence if item.get("type") == "embeddings"
                       and item.get("cardId") == self.created_id]
            require(bool(vectors) and self.vectors(self.created_id) == vectors[-1],
                    "New card embedding/metadata no longer matches its previously verified state")
            self.assert_vector(self.created_id)
            recorded_cards = [item["value"] for item in evidence if item.get("type") == "card_snapshot"
                              and item.get("cardId") == self.created_id]
            if recorded_cards:
                expected = recorded_cards[-1]
                self.created_card = self.assert_card(expected)
                require(self.created_card["updatedAt"] == expected["updatedAt"], "Card timestamp differs from the prior snapshot")
                reconstruction = "Exact previously verified card snapshot and vector metadata/hash"
            else:
                # Older evidence predates full card snapshots. Recover its exact
                # checked fields from OCR + the fixed UI edits + the successful
                # update arguments, while explicitly limiting timestamp claims.
                recognized = [item["value"]["card"] for item in evidence if item.get("type") == "ocr"]
                require(len(recognized) == 1, "Legacy resume needs the original recognized editable card")
                expected = {field: recognized[0].get(field, [] if field == "tags" else "") for field in FIELDS}
                expected.update(id=self.created_id, tags=["브라우저검증", "시연명함"], memo="브라우저확인완료")
                updates = []
                for item in evidence:
                    event = item.get("value", {})
                    if item.get("type") == "event" and event.get("type") == "done" and event.get("failed") is False:
                        updates.extend(json.loads(argument.split(" ", 1)[1]) for argument in event.get("toolArguments", [])
                                       if argument.startswith("update_business_card "))
                require(len(updates) == 1 and updates[0].get("card_id") == self.created_id
                        and updates[0].get("updates") == {"memo": "브라우저확인완료"}
                        and not updates[0].get("clear_fields"), "Legacy successful modification evidence is ambiguous")
                self.created_card = self.assert_card(expected)
                stamp = datetime.fromisoformat(self.created_card["updatedAt"].replace("Z", "+00:00"))
                elapsed = max(vector["updated_at_millis"] for vector in vectors[-1]) - stamp.timestamp() * 1000
                require(-1000 <= elapsed <= 10_000, "Card timestamp is inconsistent with its logged embedding refresh")
                reconstruction = ("Legacy OCR/fixed-edit/successful-update field reconstruction plus exact vector metadata/hash; "
                                  "prior exact card timestamp unavailable, checked within 10 seconds of logged refresh")
            self.record("resume_state_verified", cardId=self.created_id, method=reconstruction,
                        sourceLog=str(source), sourceSha256=hashlib.sha256(raw).hexdigest())

            # Carry forward only actual passed boundaries. An earlier SMS failure
            # remains a failure in its source log and is never marked reused.
            reusable = required | {"seeded_surname_selection_and_target_switch", "validate_reused_seeded_evidence"}
            for item in evidence:
                if item.get("type") == "step_passed" and item.get("step") in reusable:
                    reused = {"step": item["step"], "sourceLog": str(source),
                              "sourceSha256": hashlib.sha256(raw).hexdigest(), "previousSeconds": item["seconds"],
                              "reason": "Prior actual pass; required model/browser/database/seed/new-card/vector state revalidated"}
                    self.reused.append(reused)
                    self.record("step_reused", **reused)
                elif item.get("type") == "step_reused" and item.get("step") == "seeded_surname_selection_and_target_switch":
                    original_source = Path(item["sourceLog"])
                    require(original_source.is_file()
                            and hashlib.sha256(original_source.read_bytes()).hexdigest() == item["sourceSha256"],
                            "Original reused seeded-search evidence has changed or is unavailable")
                    reused = {**item, "throughLog": str(source), "throughLogSha256": hashlib.sha256(raw).hexdigest()}
                    reused.pop("type", None)
                    self.reused.append(reused)
                    self.record("step_reused", **reused)

        with self.step("resume_reset_and_registered_card_search"):
            require(self.api("/api/reset", method="POST").get("ok") is True, "Fresh session reset failed")
            self.turn(self.created_card["name"] + " 명함 찾아줘", required=("search_contacts",), exact_ids=[self.created_id])
        with self.step("current_target_company_and_email_followups"):
            self.turn("그 사람 회사는?", required=("get_contact",), exact_ids=[self.created_id],
                      contains=(self.created_card["company"],))
            self.turn("그 사람 이메일은?", required=("get_contact",), exact_ids=[self.created_id],
                      contains=(self.created_card["email"],))
        self.check_compose_actions(self.created_card)
        self.check_seed_final()

    def action(self, result, kind):
        require(bool(result["drafts"]), "Compose evidence strings are missing")
        actions = [action for action in result["actions"] if action.get("type") == kind]
        require(len(actions) == 1, f"Expected one real browser {kind} action: {result}")
        action = actions[0]
        require(isinstance(action.get("id"), str) and action["id"], "Browser actions need a stable edit/export ID")
        if kind in ("email", "sms"):
            require(isinstance(action.get("to"), list) and action["to"]
                    and all(isinstance(value, str) for value in action["to"]), "Compose recipients must be a string array")
        self.record("browser_action", kind=kind, value=action, externallySubmitted=False)
        return action


def main():
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", required=True)
    parser.add_argument("--db", required=True, type=Path)
    parser.add_argument("--image", required=True, type=Path)
    parser.add_argument("--log", required=True, type=Path)
    parser.add_argument("--timeout", type=float, default=300, help="Per request/turn timeout in seconds")
    parser.add_argument("--wait-seconds", type=float, default=300, help="Only retry connection refusals while the server starts")
    resume = parser.add_mutually_exclusive_group()
    resume.add_argument("--reuse-seeded-log", type=Path,
                        help="Reuse this one earlier actual passed seeded-search step only if models/DB/fingerprint still match")
    resume.add_argument("--resume-actions-log", type=Path,
                        help="Revalidate prior OCR/save/edit state, then run fresh search/company/email/mail/SMS/calendar checks")
    args = parser.parse_args()
    parsed = urlsplit(args.url)
    require(parsed.scheme == "http" and parsed.hostname in ("127.0.0.1", "localhost", "::1")
            and not parsed.query and not parsed.fragment and parsed.path in ("", "/"),
            "Use the local browser server origin only; never submit test data externally")
    require(args.timeout > 0 and args.wait_seconds >= 0, "Timeout values must be positive")
    require(args.db.is_file() and args.image.is_file(), "Database and explicitly approved demo image must exist")
    stem = args.db.stem.lower()
    require(any(word in stem for word in ("isolated", "test", "check", "verification")),
            "The DB name must identify an isolated verification copy")
    require(args.db.name.lower() != "hjp-desktop.db", "Never test against the regular user database")
    require(args.log.resolve() not in (args.db.resolve(), args.image.resolve()), "Log cannot overwrite input data")
    for source_log in (args.reuse_seeded_log, args.resume_actions_log):
        if source_log:
            require(source_log.is_file(), "Prior actual-check log must exist")
            require(args.log.resolve() != source_log.resolve(), "Use a separate log; never overwrite the reused evidence")
    args.log.parent.mkdir(parents=True, exist_ok=True)
    check = LiveCheck(args)
    try:
        check.run()
    except Exception as error:
        check.record("summary", passed=False, seconds=round(time.monotonic() - check.started, 3),
                     completedSteps=check.completed, reusedSteps=check.reused,
                     createdCardId=check.created_id, error=str(error),
                     traceback=traceback.format_exc(), sourceDataDeleted=False, externallySubmitted=False)
        print(f"FAIL: {error}\nEvidence: {args.log}", file=sys.stderr, flush=True)
        return 1
    else:
        check.record("summary", passed=True, seconds=round(time.monotonic() - check.started, 3),
                     completedSteps=check.completed, reusedSteps=check.reused, createdCardId=check.created_id,
                     boundary="Actual PC Gemma/OCR/KIE/ONNX; editable local browser drafts, no external submission; Android parity not inferred",
                     androidVerified=False, sourceDataDeleted=False, externallySubmitted=False)
        print(f"PASS: {len(check.completed)} fresh browser checks, {len(check.reused)} prior steps explicitly reused; no mail/SMS/calendar submission", flush=True)
        return 0
    finally:
        check.log.close()


if __name__ == "__main__":
    raise SystemExit(main())
