# scripts

저장소 루트에서 실행합니다. 모델 파일은 Git에 없으므로 [README 8-1](../README.md#8-실행-방법)에 따라 먼저 준비합니다.

## 데이터 준비

| 파일 | 하는 일 |
|---|---|
| `build_cards_json.py` | 합성 명함 라벨 5,000장을 `data/cards_5000.json`으로 변환 |
| `build_test_dataset.py` | 통제용 명함 60장 `data/cards_test.json` 생성 |
| `build_eval_dataset.py` | 위 두 셋으로 평가·앱 기준 1,000장 `data/cards_eval1000.json` 생성과 자동 검사 |
| `precompute_embeddings.py` | 명함 벡터 사전 계산<br>`--copy-to-assets`로 앱 자산에 복사 |
| `card_fingerprint.py` | 카드와 벡터가 짝이 맞는지 보는 지문 (다른 스크립트가 불러 씀) |

데이터를 다시 만들면 `build_eval_dataset.py`와 `precompute_embeddings.py --copy-to-assets`를 함께 실행합니다.

## 검색·멀티턴 평가

| 파일 | 하는 일 |
|---|---|
| `eval_search.py` | 검색 Recall@5·P@R·MRR·기권 정확도 (LLM 미사용) |
| `build_search_bench.py` | 검색 시험지를 `bench/hjp_search_v1.json`으로 동결 |
| `hybrid_server.py` | 멀티턴 평가용 노트북 검색·대화 서버 (`:8100`) |
| `eval_multiturn.py` | 라우팅·JGA·Hit@5·체크리스트·Faithfulness 등 멀티턴 평가 |
| `export_multiturn_app_suite.py` | 멀티턴 165 시나리오를 앱 계측 테스트 자산으로 내보내기<br>`--check`로 최신 여부 확인 |

## Android 빌드·실기기

| 파일 | 하는 일 |
|---|---|
| `check_apk_payload.py` | 빌드한 APK의 모델 해시·네이티브 라이브러리·1,000장 색인 검사 |
| `install_real_device_debug.ps1` | 실기기 설치, 모델 전송, 계측 테스트 실행 |
| `test_real_device_installer.ps1` | 설치 스크립트의 기기 없는 회귀 테스트 |

## 노트북 데모

| 파일 | 하는 일 |
|---|---|
| `run_laptop_demo.cmd`<br>`run_laptop_demo.ps1` | 환경 검사 → 시연용 DB 분리 → 브라우저 실행 |
| `check_laptop_setup.py` | 데모에 필요한 모델·런타임 확인 (실행기가 먼저 부름) |
| `run_desktop_web.ps1` | `:desktop` 브라우저 서버 실행 |
| `run_desktop_chat.ps1` | `:desktop` CLI 대화와 회귀 실행 |
| `desktop_gemma_bridge.py` | JVM 러너가 부르는 Python LiteRT-LM Gemma 연결 |

## 노트북 실제 모델 검사

실제 모델 서버를 띄운 뒤 실행합니다. 메일·문자·일정은 초안까지만 만들고 보내지 않습니다.

| 파일 | 하는 일 |
|---|---|
| `check_host_models.py` | Gemma·임베딩·OCR·KIE 모델의 PC 실행 확인 |
| `check_desktop_web.py` | `eval/` 회귀 케이스를 HTTP/SSE로 실행해 도구·ID·근거 판정 |
| `check_desktop_regression.py` | CLI 대화 기록을 `eval/` 회귀 케이스로 판정 |
| `check_desktop_live.py` | 분리한 1,000장 DB에서 명함 등록·수정 승인·검색·작성 초안 확인 |
| `check_desktop_calendar.py` | 일정 초안 생성 확인 |
| `check_desktop_ocr_save.py` | OCR → 저장 → 임베딩 → 검색 반영 확인 |
