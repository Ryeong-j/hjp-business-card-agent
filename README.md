# HJP 한정판 — 기기 안에서 도는 AI 명함 관리 앱 (OCR · 하이브리드 검색 · 멀티턴 에이전트)

> 🏆 Human AI Studio Festival 2026 우수상 · 📅 2026.06 – 2026.11 (이 저장소 커밋 기준) · 🏫 상명대학교 휴먼AI공학전공 캡스톤디자인 · 👥 팀 한정판(HJP) 5명

## 프로젝트 소개

명함에는 이름·회사·전화번호·이메일 같은 개인정보가 들어 있습니다. 그런데 기존 명함 앱은 사진을 서버로 보내 인식하고 클라우드에 저장하는 경우가 많고, 글자를 읽어 연락처에 넣는 데서 끝나서 "그 사람한테 메일 써 줘" 같은 후속 업무로 이어지지 않습니다.

HJP는 명함 촬영 → 글자 인식(OCR)과 항목 분류(KIE) → 저장 → 자연어 검색 → 대화형 후속 질문 → 메일·문자·일정 작성 화면 연결까지를 **Android 기기 안에서** 처리합니다. 모델을 한 번 준비하면 네트워크 없이 동작합니다.

이 저장소는 따로 개발하던 세 트랙(OCR · 검색 · 멀티턴 에이전트)을 하나로 합친 통합본입니다. 같은 Kotlin 코드를 노트북 러너에서도 돌려서 휴대폰 없이 검증하고 시연할 수 있습니다.

## 주요 기능

- **명함 인식**: 촬영하거나 갤러리에서 고른 사진을 PP-OCRv5로 검출·인식(ONNX Runtime)하고, 글줄 방향 분류기로 뒤집힌 글줄을 바로 세웁니다. MiniLM KIE 분류기가 이름·회사·직함·연락처 같은 항목으로 나누고, 사용자가 확인한 뒤 저장합니다.
- **하이브리드 검색**: Room FTS4 키워드 검색(정확 구문 → 전체 단어 → 접두어 → LIKE+동의어, 4단계)과 EmbeddingGemma-300M(768차원) 의미 검색을 RRF(k=60)로 합칩니다.
  - 전화번호·이메일 질의는 의미 검색을 빼고 키워드로만 찾습니다.
  - 질문에서 이름·지역·직함 조건을 읽어 결과를 거르거나 정렬합니다.
  - 데이터에 없는 이름이나 지역을 물으면 결과를 지어내지 않고 "없다"고 답합니다(기권).
- **멀티턴 에이전트**: Gemma 4 E2B(LiteRT-LM)가 도구 7종(`search_contacts`, `get_contact`, `count_contacts`, `update_business_card`, `get_current_datetime`, `create_calendar_event`, `open_compose`) 가운데 하나를 고릅니다.
  - "그 사람 회사는?" 같은 대명사·생략형 후속 질문, "두 번째 사람", "처음에 물어본 사람" 같은 순서 지시, "A씨 말고 B씨" 같은 정정을 이어서 처리합니다.
  - 명함 상세 항목과 개수 질문은 도구 결과에서 코드가 바로 답을 만듭니다. 비어 있는 항목은 "정보가 없습니다"라고 답해서, 모델이 옆 칸 값으로 채워 넣지 못하게 합니다.
- **사용자 확인 원칙**: 메일·문자·일정은 작성 화면(초안)을 여는 데까지만 하고, 실제 발송·등록은 사용자가 합니다. 명함 수정도 변경 전후 값을 보여 주고 승인을 받은 뒤에 반영합니다.
- **노트북 브라우저 데모**: 앱과 같은 에이전트 커널·도구·검색 코드에 실제 Gemma(Python LiteRT-LM)·ONNX 임베딩·OCR/KIE를 붙여 브라우저에서 시연합니다. 명함 등록·수정·검색·대화와 작성함(`.eml`/`.txt`/`.ics` 저장)을 제공합니다.
- **평가 도구**: 검색(`scripts/eval_search.py`), 멀티턴(`scripts/eval_multiturn.py`), 고정 챌린지 셋(`benchmark_final50_v3/`) 평가 스크립트가 들어 있습니다.

## 시스템 구조

```mermaid
flowchart LR
    subgraph REG["① 명함 등록 — :core-ocr"]
        direction TB
        A["촬영 / 갤러리"] --> B["PP-OCRv5 검출·인식"]
        B --> C["글줄 방향 분류"]
        C --> D["MiniLM KIE 항목 분류"]
        D --> E["사용자 확인 후 저장"]
    end

    subgraph CHAT["② 대화 — :agent-core"]
        direction TB
        Q["자연어 질문"] --> R["DeterministicTurnRouter<br/>되짚기 · 지시어 · 정정 선판정"]
        R --> G["Gemma 4 E2B · LiteRT-LM<br/>도구 선택"]
        G --> T1["search_contacts · get_contact<br/>count_contacts · update_business_card"]
        G --> T2["open_compose · create_calendar_event<br/>get_current_datetime"]
        T1 --> W["AgentWorkflowPolicy<br/>도구 연쇄 검증"]
        T2 --> W
        W --> ANS["답변 + 근거 명함"]
    end

    E --> DB[("Room / SQLite<br/>명함 · FTS4 색인 · 768차원 벡터")]
    T1 <--> S["하이브리드 검색 — :search-core<br/>FTS4 4단계 + EmbeddingGemma<br/>→ RRF(k=60) → 필드 조건 · 기권"]
    S <--> DB
```

- **규칙은 한 벌만 둡니다.** 검색·라우팅·OCR 규칙은 화면이 없는 순수 Kotlin/Java 모듈에 두고, 앱(`:app`)과 노트북 러너(`:desktop`)가 같은 코드를 씁니다. 저장소·임베더·모델·자산은 인터페이스로 주입합니다.
- **노트북 결과가 폰 결과를 대신할 수 있게 맞췄습니다.** 노트북 러너도 SQLite에서 같은 SQL·같은 FTS4 설정을 씁니다. 다만 Android의 EmbeddingGemma(TFLite + AI Edge RAG SDK)는 arm64 전용이라, 노트북은 ONNX export를 씁니다.
- **화면과 채팅이 같은 검색을 씁니다.** 목록에서 찾은 사람과 채팅에서 찾은 사람이 달라지지 않도록, 화면도 도구와 같은 저장소 인스턴스를 봅니다.

## 기술 스택

| 영역 | 기술 |
|---|---|
| Android 앱 | Kotlin 2.2, Jetpack Compose (Material3), Room 2.8 (SQLite FTS4), AGP 9.2, compileSdk 36 / minSdk 24 |
| OCR · KIE | PaddleOCR PP-OCRv5 검출·인식, PP-LCNet 글줄 방향 분류, MiniLM KIE 분류기(int8 ONNX), ONNX Runtime 1.22 + onnxruntime-extensions, OpenCV |
| 검색 | Room FTS4 (`unicode61`, prefix 2·3·4), EmbeddingGemma-300M (Android: TFLite + Google AI Edge RAG SDK 0.3.0 / PC: ONNX), Reciprocal Rank Fusion |
| LLM · 에이전트 | Gemma 4 E2B, LiteRT-LM 0.16.1, kotlinx-serialization, Kotlin Coroutines |
| 노트북 러너 | JVM(Java 21), SQLite JDBC, ONNX Runtime(JVM), Python LiteRT-LM 브리지, 브라우저 UI |
| 평가 | Python 평가 스크립트, sentence-transformers(검색 평가의 질의 임베딩) |

## 결과

- 🏆 **Human AI Studio Festival 2026 우수상**

> 아래 검색·멀티턴·실기기 수치는 **2026년 8월~9월 초, 통합 전 검색·멀티턴 스택**에서 잰 값입니다(근거: [`docs/성능지표.md`](docs/성능지표.md), [`docs/성능지표_2026-09-08.md`](docs/성능지표_2026-09-08.md)). 9월에 에이전트 커널(Agent_0910)로 옮긴 뒤 같은 평가셋으로 다시 잰 기록은 이 저장소에 없습니다.

**검색** — `scripts/eval_search.py`, 합성 명함 1,000장 · LLM 미사용

| 평가셋 | Recall@5 | P@R | MRR | 기권 정확도 |
|---|---|---|---|---|
| 질의 203개 (순위 평가 183 + 기권 20) · 최종 발표 수치 | 0.930 | 0.880 | 0.926 | 7/20 |
| 질의 317개 동결 셋 `hjp_search_v1` (순위 평가 282 + 기권 35) | 0.951 | 0.916 | 0.950 | 17/35 |

두 줄의 차이는 시험지 구성에서 온 것이고, 검색기가 좋아진 것이 아닙니다. 두 셋에 함께 있는 기권 20문항의 점수는 7/20으로 같습니다.

동결 셋을 유형별로 보면 이름·회사명·전화번호 조회는 만점입니다. 가장 약한 곳은 의미로만 찾아야 하는 개념형(hard) 질의(P@R 0.456)와 기권입니다. 기권 실패의 대부분은 "우주비행사"처럼 데이터에 없는 직업명이었는데, 이런 질의는 개념형 질의와 원리적으로 구분되지 않습니다.

**멀티턴 고정 챌린지 셋** — `benchmark_final50_v3/`, 팀원이 만든 50 시나리오 / 244턴

| 범주 | 수정 전 | 수정 후 |
|---|---|---|
| 장거리 재활성화 | 0/10 | 10/10 |
| 담화 순서 지시 ("처음에 물어본 사람") | 0/10 | 10/10 |
| 빈 필드 기권 | 5/10 | 10/10 |
| 근접 상태 유지 | 7/10 | 9/10 |
| 대상 정정 | 4/10 | 8/10 |
| **합계** | **25/50** | **47/50** |

외부에서 만든 고정 셋이라 "내 코드가 내 정답 라벨과 맞는다"는 자기충족 문제가 없습니다. 멀티턴 지표 중 유일하게 실제 개선을 보여 주는 값입니다.

**멀티턴 자체 평가** — `scripts/eval_multiturn.py`, 카드 데이터에서 생성한 139 시나리오 / 386턴 (2026-08 판. 정답 라벨도 개발 측이 만든 시험지라 회귀 확인용으로 봐야 합니다)

| 지표 | 값 | 범위 |
|---|---|---|
| 체크리스트 (필수 값 포함 여부) | 0.965 | LLM이 실제로 생성한 턴만 (279/289) |
| Answer Relevancy (물은 항목의 값을 답했나) | 0.958 | 정답 카드가 있는 턴의 요청 항목 316/330 |
| Faithfulness (답한 값이 그 턴의 카드 안에 있나) | 1.000 | 주장 264/264 |

**에이전트 도구 호출 평가** — 팀 에이전트 평가셋 400 시나리오 / 1,918턴 (최종 발표자료 기준)

| Task Success | Tool Selection | Argument Accuracy | E2E Tool-call |
|---|---|---|---|
| 72.00% (288/400) | 82.85% (1,589/1,918) | 96.25% (1,644/1,708) | 76.32% (1,644/2,154) |

**실기기** — 갤럭시 S21, 디버그 APK, 온디바이스 추론

- LLM이 답하는 턴: 5.7–9.3초
- LLM을 거치지 않는 경로(개수·기권·기능 안내·빈 칸·여러 항목): 0.05–0.76초

**알려진 한계**

- Gemma·EmbeddingGemma까지 포함한 전체 모델 검증에는 arm64 실기기가 필요합니다. EmbeddingGemma SDK가 arm64 전용이기 때문입니다.
- 새로 촬영한 명함의 임베딩은 폰(양자화 TFLite)과 노트북(fp32 ONNX)에서 조금 다르게 나옵니다. 번들된 1,000장은 미리 계산한 벡터를 함께 쓰므로 같습니다.
- 로그인 화면(SCR-01)은 화면만 있고 인증 백엔드는 없습니다.

## 나의 역할 (정성령)

발표자료의 역할분담은 **현행 서비스 기능 조사 · 최종 데이터셋 구축 · AI Agent 설계 · Agent 검색시스템 앱 제작**입니다. 이 저장소 커밋 99개 중 84개가 제 커밋이고, 담당 범위는 아래와 같습니다.

**1. 검색 시스템 (2026.07–08)**

- EmbeddingGemma를 AI Edge RAG SDK로 온디바이스에서 돌리고, 명함 벡터는 PC에서 미리 계산해 APK에 넣었습니다.
- 팀 검색 브랜치의 FTS4 단계별(티어드) 키워드 검색을 합성 명함 5,000장으로 A/B 검증한 뒤 앱에 넣었습니다(Recall@1 0.76 → 0.94, 전화번호 조회 MRR 0.19 → 1.00).
- 전화·이메일 라우팅, 없는 이름·지역 기권, 이름·지역·직함 조건 필터, 조건별 개수 세기(`count_contacts` 도구)를 만들었습니다.
- 개선 전후를 측정하고 효과가 없던 시도는 되돌렸습니다. 예: 직함 완화 규칙은 203질의에서 한 번도 발동하지 않으면서 거짓 답만 만들어 삭제했습니다.

**2. 평가 데이터와 평가 도구**

- 합성 명함 5,000장에서 1,000장 평가셋을 만들고 정제했습니다(`scripts/build_eval_dataset.py`). 동명이인 비율을 51.4%에서 3.2%로 낮추고, 이메일 도메인을 회사명에서 만들고, 주소의 시·도와 시군구를 맞췄습니다. 빌드할 때 자동 검사가 돌도록 했습니다.
- `scripts/eval_search.py`와 `scripts/eval_multiturn.py`를 만들었습니다. 멀티턴 평가는 라우팅·JGA·Hit@5·체크리스트·Faithfulness·Answer Relevancy·pass^k를 잽니다.
- 팀원이 만든 Final50 v3 셋을 실행해 담화 순서 지시, 정정 발화, 빈 칸 질문 등에서 결함을 찾아 고쳤습니다(25/50 → 47/50).

**3. 멀티턴 대화 처리**

- 대명사와 생략형 후속 질문, 조건 누적("그중에 변호사만"), 순서 지시와 담화 순서 지시, 정정 발화를 처리했습니다.
- 빈 칸 질문과 여러 항목 질문은 LLM 대신 코드가 답하게 했고, "직장이 어디야?" 같은 표현은 질의 정규화로 회사 질문으로 읽게 했습니다.

**4. 세 트랙 통합 (2026.09)**

- OCR·검색·멀티턴을 모듈 구조로 합쳤습니다. `:core-ocr`은 플랫폼에 묶이지 않게 만들고, 저장소·모델·자산은 인터페이스로 주입했습니다.
- 팀원의 에이전트·도구 계층(Agent_0910)을 들여와 앱을 그 커널 위로 옮겼습니다. 이 과정에서 빠졌던 주소·이메일 색인, 기권, 후속 질문 기능을 복원했습니다.
- 목업(SCR-01~09)을 바탕으로 화면을 구현하고 OCR → 저장 → 검색을 연결했습니다.
- KIE 분류기 학습 체크포인트를 ONNX로 변환했습니다(재학습 아님). 안 쓰는 다국어 어휘를 잘라 APK를 416MB에서 330MB로 줄였습니다. 분류기 헤드와 인코더 텐서는 비트 단위로 같은지 확인했습니다.
- 글줄 방향 분류기(PP-LCNet, 공개 사전학습 가중치)를 OCR 경로에 넣었습니다.

**5. 모델 배포와 실기기 검증**

- 사용자에게 토큰을 요구하지 않는 모델 준비 흐름을 만들었습니다. 임베딩 모델은 APK에 넣고, Gemma는 앱 안에서 백그라운드로 내려받습니다.
- 실기기 설치 스크립트를 만들고 갤럭시 S21에서 검증했습니다.

**6. 노트북 러너와 브라우저 데모 (2026.09–11)**

- `:desktop` 모듈이 앱과 같은 커널·도구·검색을 돌리도록 만들었습니다(SQLite FTS4 같은 SQL, ONNX 임베딩, Python Gemma 브리지).
- 브라우저 명함 관리, 승인 후 수정, 편집 가능한 메일·문자·일정 작성함, 원클릭 시연 실행기(`HJP_Live_Demo.cmd`)를 만들었습니다.

## 폴더 구조

| 경로 | 내용 | 플랫폼 |
|---|---|---|
| `app/` | Android 앱: Compose UI, Room, LiteRT-LM·ONNX 런타임 연결 | Android |
| `core-ocr/` | OCR 검출·인식·글줄 방향·KIE (`OcrPipeline`, `KieParser`, `OcrCardMapper`) | Kotlin/JVM |
| `search-core/` | 하이브리드 검색: RRF, 필드 조건, 기권, RAG 컨텍스트 | Java |
| `agent-core/` | 턴 라우팅과 도구 호출 루프 (`AgentKernel`, `DeterministicTurnRouter`, `AgentWorkflowPolicy`, `AgentSession`) | Kotlin/JVM |
| `agent-contract/`, `tool-contract/` | 모델 경계와 도구 계약 | Kotlin/JVM |
| `tool-contact/`, `tool-datetime/` | 명함·날짜 도구 | Kotlin/JVM |
| `tool-android-intents/` | 메일·문자·일정 작성 화면 열기 | Android |
| `llm-litert/` | LiteRT-LM Gemma 게이트웨이 | Android |
| `agent-local-gateway/` | 모델 없이 도구를 고르는 규칙 게이트웨이, 공용 시스템 프롬프트 | Kotlin/JVM |
| `desktop/` | 노트북 러너: CLI와 브라우저 시연 | JVM + Python |
| `device-evidence/` | 실기기 평가 기록 형식 | Kotlin/JVM |
| `scripts/` | 데이터 빌드, 임베딩 사전 계산, 평가, 설치·시연 실행 스크립트 | Python / PowerShell |
| `data/` | 합성 명함 데이터(평가 기준은 `cards_eval1000.json`)와 사전 계산 벡터 | — |
| `benchmark_final50_v3/` | 멀티턴 고정 챌린지 셋과 채점 스크립트 | Python |
| `tools/` | KIE ONNX 변환·검증, 에이전트 평가 정규화 도구 | Python |
| `docs/` | 성능 지표, 검색 구조, 통합 인수인계, 시연 안내 | — |

## 실행 방법

**요구사항**: JDK 21, Android SDK(compileSdk 36). Gradle wrapper가 들어 있습니다.

### 1. 모델 준비

용량이 커서 Git에서 뺀 파일이 3개 있습니다. 파일이 없거나 해시가 맞지 않으면 빌드가 실패합니다. 정확한 파일명·출처·SHA-256은 [`docs/서비스형_모델준비_2026-09-16.md`](docs/서비스형_모델준비_2026-09-16.md)와 [`docs/OCR_ASSETS.md`](docs/OCR_ASSETS.md)에 있습니다.

| 파일 | 넣을 위치 |
|---|---|
| KIE 분류기 `kie_minilm_int8.onnx` | `app/src/main/assets/ocr/` |
| `embeddinggemma-300m.tflite`, `sentencepiece.model` | 환경변수 `HJP_MODEL_DIR`가 가리키는 폴더 |

OCR 검출·인식·글줄 방향 모델과 KIE 토크나이저, 명함 1,000장과 벡터 색인은 저장소에 들어 있습니다. Gemma 4 E2B(2.59GB)는 APK 빌드에 필요 없습니다. 앱 사용자가 약관에 동의한 뒤 앱 안에서 내려받습니다.

### 2. Android 앱 빌드와 테스트

```powershell
$env:HJP_MODEL_DIR = "<모델 폴더>"
.\gradlew.bat :app:assembleDebug
python scripts/check_apk_payload.py        # 필수 모델 해시 · 네이티브 라이브러리 · 1,000장 색인 검사

# 단위 테스트 (실제 모델·실기기 검증과는 별개)
.\gradlew.bat test :app:testDebugUnitTest :tool-android-intents:testDebugUnitTest
```

### 3. 노트북 브라우저 데모

Gemma 4 E2B `.litertlm` 파일, EmbeddingGemma ONNX export, Java 21, Python LiteRT-LM을 따로 준비해야 합니다. 실행기는 필수 파일을 먼저 검사하고, 빠진 파일이 있으면 멈춥니다.

```powershell
.\HJP_Live_Demo.cmd                       # 환경 검사 → 시연용 DB 분리 → 브라우저 실행 (http://127.0.0.1:8765)
.\scripts\run_desktop_web.ps1 -Browser     # 실제 모델 + 명함 관리 + 작성함
.\scripts\run_desktop_chat.ps1             # 실제 모델 CLI 대화
```

사용하는 환경변수(이름만): `HJP_MODEL_DIR`, `HJP_GEMMA_MODEL`, `HJP_EMBED_MODEL_DIR`, `HJP_PYTHON`, `HJP_DESKTOP_DB`, `HJP_DESKTOP_JAVA_HOME`. 자세한 내용은 [`docs/노트북_라이브시연_2026-11-03.txt`](docs/노트북_라이브시연_2026-11-03.txt)에 있습니다.

### 4. 평가

```bash
python scripts/eval_search.py        # 검색 평가. models/embeddinggemma-300m(Git 제외)과 sentence-transformers 필요
python scripts/eval_multiturn.py     # 멀티턴 1~3층(dry-run). scripts/hybrid_server.py 서버를 먼저 띄워야 함
```

## 팀 & 크레딧

**팀 한정판(HJP)** — 상명대학교 휴먼AI공학전공·빅데이터융합전공

| 이름 | 역할 (학기말 발표 역할분담) | 이 저장소·관련 저장소에서 확인되는 기여 |
|---|---|---|
| 이*정 (팀장) | OCR 모델 경량화 조사, 챗봇 검색시스템 조사, AI Agent 설계, Agent 도구 호출 앱 제작 | 에이전트 도구 시스템 초기 구현(`create_calendar_event`, `open_compose`) |
| **정성령** | 현행 서비스 기능 조사, 최종 데이터셋 구축, AI Agent 설계, Agent 검색시스템 앱 제작 | 위 [나의 역할](#나의-역할-정성령) 참고 (커밋 84/99) |
| 정*민 | OCR 구조 및 모델 경량화 조사, OCR & KIE 파인튜닝, Agent 검색시스템 앱 제작 | — |
| 한*범 | OCR 구조 및 모델 경량화 조사, OCR 고도화 & KIE 파인튜닝, OCR 웹앱 제작 | — |
| 한*별 | 현행 서비스 기능 조사, 최종 데이터셋 구축, AI Agent 설계 | 에이전트·도구 계층 `Agent_0910` 브랜치 작성, 앱 테마·임베딩 캐시 마이그레이션·AI 시작 흐름·다중 후보 선택 수정 |

- **커밋 기록**: 이 저장소 커밋 99개 중 84개(`babie0511`)가 정성령, 15개가 팀원 3명의 커밋입니다.
- **원본 저장소**: [HJP-limited/integration](https://github.com/HJP-limited/integration)의 `dev` 브랜치를 커밋 기록째 옮겼습니다.
- **에이전트·도구 계층**: [HJP-limited/HJP_dataset_gen_by_v1](https://github.com/HJP-limited/HJP_dataset_gen_by_v1)의 `Agent_0910` 브랜치에서 가져왔습니다(`agent-*`, `tool-*`, `search-core`, `llm-litert`).
- **OCR·KIE 모델**: KIE 분류기는 팀 OCR 저장소 `HJP-limited/HJP_limitededition`(`r1_phase2_sprint_c`)의 학습 체크포인트를 ONNX로 변환한 것입니다. 검출·인식은 공개된 PP-OCRv5 mobile ONNX 변환본(`ilaylow/PP_OCRv5_mobile_onnx`, `monkt/paddleocr-onnx`)이고, 글줄 방향 분류기는 PaddlePaddle의 공개 사전학습 가중치입니다. 자세한 출처는 [`docs/OCR_ASSETS.md`](docs/OCR_ASSETS.md)에 있습니다.
- **멀티턴 고정 셋**: Final50 v3는 팀원이 만든 셋입니다.
- **데이터**: `data/`의 명함은 전부 합성 데이터입니다. 실존 인물의 정보가 아닙니다.
- **외부 모델**: PaddleOCR, Gemma 4 E2B, EmbeddingGemma-300M은 각 배포처의 이용 조건을 따릅니다.
- **라이선스**: 원본 저장소에는 라이선스가 지정되어 있지 않습니다.
