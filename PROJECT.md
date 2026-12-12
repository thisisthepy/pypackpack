# PROJECT: pypackpack

Python 프로젝트를 여러 플랫폼(데스크톱, Android, iOS, WASM)으로 배포하기 위한 빌드 도구.
Python 확보, 의존성 해석(`uv`), 컴파일(Meson), 번들링을 맡는다. GraalVM 네이티브 CLI
`pypackpack`(`ppp`) 이면서, `toolchain` 이 호출하는 JVM 라이브러리
(`org.thisisthepy.python.multiplatform:packpack:1.0.0`) 이기도 하다.

## 사양의 출처

| 무엇 | 어디 |
|---|---|
| 의도 / 계약 | `docs/INTENT.md` / `docs/SPEC.md` (항목마다 `Status:`) |
| 생태계 안에서의 역할 | `python-multiplatform` 저장소의 `docs/design/ecosystem.md` §1, §5 |
| 알려진 결함 | `docs/issues/KNOWN_ISSUES.md` |
| 체크리스트 | GitHub 이슈 `thisisthepy/pypackpack#2` (초기 개발), `#1` (의존성 관리), `#5` (플랫폼 마커) |

## 현재 상태 (2026-10-03, 코드와 테스트를 읽고 판정)

**구현 (테스트 있음)**
- `python list` / `find` / `uninstall` (`~/.pypackpack/python/registry.properties` 우선, 설치 루트 스캔)
- `python install`: CPython 3.15t 만 (#72). 데스크톱, Android, iOS 모두 `3.15.0t` 를 설치한다 (데스크톱은
  python-build-standalone 20261013 free-threaded, Android 와 iOS 는 thisisthepy/python-multiplatform 의
  `cpython-3.15.0t-mobile`, #124; `3.15`·`3.15t` 가 이것을 가리킨다). 3.14.7·3.13.0 은 제거했다. 모든 아카이브를
  `PythonDistributions.kt` 에 고정한 SHA-256 으로 압축 해제 전에 검증하고, 불일치하면 실패한다. 스테이징 디렉터리에 받고 풀어서 옮기므로 실패해도 아무것도 남지 않는다. 가짜 아카이브로
  테스트 (`DefaultBackendTest`, `PythonDistributionsTest`); 실제 다운로드 테스트는 없음
- `installPython(version, target, installDir)` (라이브러리 API, #37): 같은 고정·검증 후 주어진 디렉터리를
  통째로 교체한다(옆 스테이징에서 이름 바꾸기). `projectRoot()`(`user.dir`)·`.venv`·레지스트리는 건드리지
  않는다. 가짜 아카이브 테스트 4개 (`DefaultBackendTest.installPython_explicitInstallDir*`)
- `target add` / `remove` (워크스페이스 멤버까지 전파, `src/<family>/<import name>/__init__.py` 생성, #188)
- `<package> remove --target`: `uv` 가 다시 쓴 `sys_platform` 마커도 매칭 (예전 결함 해결)
- `<package> sync`: 타깃별 `build/crossenv/<target>` 에 `uv pip install --target` 로 설치.
  `aarch64-linux-android` / `arm64-apple-ios` 에 실제 휠(`six`, `markupsafe`)을 설치하는 테스트
  (`UVBackendRealInstallTest`, 네트워크와 `uv` 필요) 있음
- `installDependenciesToTarget(..., requirements: List<String>? = null)` (라이브러리 API, #36); 목록을 주면
  `-r pyproject.toml` 대신 요구사항을 `uv pip install` 위치 인자로 그대로 전달(`pyproject.toml` 불필요, 빈 목록은
  성공한 no-op, `null` 은 기존 동작). 가짜 러너 테스트 4개 + 네트워크 테스트 1개 (`UVBackendRealInstallTest`)
- 번들 `resource`, `single`, `fat`, `patch`: `instant`, `bytecode` (휠 번들은 #192). `native` 실제 빌드는 Android·iOS(macOS)·Windows 에서 CI 통과
  (test.yml 48929995151, 2026-12-12)
- GraalVM 네이티브 CLI: test.yml `native` 잡이 네 플랫폼에서 빌드하고 모든 명령 그룹을 실행, 통과 (48929995151, 2026-12-12)
- `build <package> source [fat|single|patch]` (컴파일 후 번들), `build <package> resource` (#81). 대상은 정규 트리플로
  바꾸고 기본값은 이 컴퓨터. 번들 경고는 `warning: …` 으로 출력. CLI 테스트 8개 (`BuildCommandTest`)
- CLI 도움말, 통과 플래그(`--dev`, `--extra-index-url …`) 파싱
- Cargo 백엔드 1단계 (#92): 호스트만. crate 탐지 (Python 패키지 안 `Cargo.toml` 규약 + `[tool.ppp.rust]`), maturin 1.15.0
  (`uv tool run`, abi3t), 확장 파일을 Meson 이 설치한 `site-packages` 의 모듈 경로에 둔다 (C 확장과 같은 길, `single`·`fat` 이 실어 감).
  `build` 가 Meson 뒤에 실행.
  실제 crate 빌드 테스트는 `PPP_CARGO_REAL_BUILD=1` 일 때만 (torchnative 배치는 탐지까지 테스트)
- Cargo 백엔드 2단계 (#94): Android (maturin + NDK clang, `libpython3.15t.so` 링크), iOS (cargo 직접, 자체 PyO3 설정,
  `Python.framework` 링크). 바이너리 검사로 확인, 기기 실행은 하지 않음
- `meson.build` 자동 생성, `meson`/`ninja` 자동 설치. 확장은 기본으로 `limited_api: '3.15'` (3.15t 에서 PEP 803
  `abi3t`), `meson setup` 은 가장 가까운 `.venv` 인터프리터로 빌드한다 (#72)
- GIL 경고 (`resource` 번들, #72): 모든 대상에서 GIL 태그 확장을 경고, 호스트에서는 3.15t `.venv` 로 확장마다
  격리 프로세스에서 import 해 `sys._is_gil_enabled()` 확인 (30초 제한, `gilImportProbe = false` 로 끔)

**부분**
- `init`, `python use`, `package add/remove`, `target list`
- `version`: `pypackpack version` 과 `v`, `--version` / `-v` (첫 줄만) 가 동작. uv 부분은 테스트 없음
- 루트 `add/remove/sync/tree`, `<package> add/tree`: CLI 전달만 테스트, `uv` 호출은 테스트 없음
- `build`: Meson 으로 C/C++ 만. `--level` / `--target` 은 디렉터리 이름만 바꾸고 교차 컴파일하지 않음
- `build` 는 컴파일 전에 `uv sync --check` 로 의존성을 확인함 (#159)
- 휠 번들(`single`, `fat`, `patch`)의 `mixed` / `native`: Meson 이 설치한 그대로 담음 (`mixed` 는 소스, 컴파일 슬롯 없음). 바꿀지는 결정 대기 (2026-12-12)

**계획 (빈 파일이거나 없음)**: 아래 두 가지를 빼고 모두 1.0 범위 (오너, 2026-11-21 21:55, 팀 리드 전달: "전부 1.0에 넣어", 범위 축소 금지 22:05). 항목은 `docs/SPEC.md` *1.0 scope*
- MSVC/XCode/Emscripten 백엔드 (`binary` 번들은 #156 에서 구현)
- 컴파일은 TypedPython 이 맡음 (오너 2026-11-21: Nuitka·Cython·Lpython 은 빌드 백엔드가 아니라 벤치마크 비교로만 남김, "Lpython도 비교군으로만"; 비교는 python-multiplatform `benchmarks/typedpython/`). 빈 자리표시 파일은 삭제
- `deploy`: `code single|fat` 만 PyPI 로 (`uv publish`, `--publish-url`·`--dry-run`, 토큰 저장 없음, #90). `resource` 는 ResourceHub, `weight` 는 BrainWave 로 ppp artifact 프로토콜 v1 (이 레포가 정의, 팀 리더 승인 2026-12-11) 로 업로드: `--publish-url` 필수, 토큰은 `PPP_RESOURCEHUB_TOKEN`/`PPP_BRAINWAVE_TOKEN` 환경변수만. 레퍼런스 서버 (`deploy/reference/ReferenceArtifactServer.kt`) 로 테스트. 실제 서버 업로드는 서버가 생기면 (#158). 패치 버전 원장 (`/v1/patches/<name>/<base>`, `/manage` 관리 페이지) 도 같은 프로토콜로 명세·클라이언트 API·레퍼런스 서버 테스트 (팀 리더 2026-12-11 (a), 1.0 포함). CLI 연결은 1.0 이후 FastTrack 과 함께
- 패치 버전 추적: 1.0 범위 (프로토콜·클라이언트 API·레퍼런스 서버) 는 구현·테스트됨 (팀 리더 결정 2026-12-11, (a)). 패치를 기록하는 명령은 1.0 이후 FastTrack 배포와 함께
- 1.0 이후 (오너 결정): FastTrack 배포 (`binary`·`patch`), 코드 최소화(minification, SPEC *Code minification*)

## 구조

```
packpack/        라이브러리 (src/main: dependency/, compile/, bundle/, deploy/, utils/): Maven 게시
                 + CLI (src/cli: pypackpack / ppp, Clikt, GraalVM native image; 게시 대상 아님, #73)
usage-example/   :packpack 에 의존하는 빌드 파일 (소스 없음)
docs/            INTENT.md, SPEC.md, issues/, locale/
.github/scripts/release/   main 용 release 브랜치 생성 스크립트와 테스트
```

## 빌드와 테스트

전제: JDK 21 (기본 JDK 25 에서는 Kotlin Gradle 플러그인이 깨진다), `PATH` 에 `python3`
(`ResourceBundlerTest` 의 `bytecode` 테스트). 네이티브 CLI 는 GraalVM `native-image` 필요.

```bash
export JAVA_HOME=/Users/ibrew/Library/Java/JavaVirtualMachines/jdk-21.0.12+8/Contents/Home
rm -rf packpack/build/test-results
./gradlew :packpack:test --rerun --console=plain > .tmp/packpack-test.log 2>&1; echo "EXIT=$?"
rm -rf packpack/build/test-results/cliTest
./gradlew :packpack:cliTest --rerun --console=plain > .tmp/cli-test.log 2>&1; echo "EXIT=$?"
./gradlew :packpack:publishToMavenLocal   # toolchain 을 이 변경으로 빌드하기 전에 반드시
bash .github/scripts/release/test-sync-release.sh   # release 동기화 스크립트 테스트
```

결과는 `packpack/build/test-results/{test,cliTest}/*.xml` 에서 센다. 2026-10-03 기준 라이브러리 135개,
CLI 26개, 실패 0 (CLI 가 아직 `:cli` 모듈이던 때). Python 테스트는 없다.

## 결정 사항

- **라이브러리와 CLI 분리**: CLI 는 `:packpack` 의 `cli` 소스셋이고 `main` 에 의존하며 반대는 없다.
  게시되는 컴포넌트는 `main` 뿐이라 라이브러리 소비자(`toolchain`)가 Clikt 를 받지 않는다. 루트 `cli/` 모듈은
  사용자 허락 없이 만든 것이라 되돌렸다 (#73, 첫 사양서 `spec.md` 의 배치를 따름).
- **백엔드 계층은 `workingDir` 를 명시적으로 받는다**: `toolchain` 은 Gradle 데몬 안에서 호출하므로
  JVM 전역 `user.dir` 에 의존하면 안 된다. 예외(`installDir` 없이 호출한 `installPython`)는 결함으로 기록.
  `compile` 의 `DefaultBackend.compile` 은 #159 부터 `workingDir` 를 받는다. `installPython(version, target, installDir)` 은
  주어진 디렉터리에만 설치하고 `projectRoot()`·`.venv`·레지스트리를 건드리지 않는다(#37, `toolchain` 의
  `build/pythonRuntime/<트리플>/<버전>/` 용).
- **미구현은 실패한 `Result`**: `UnimplementedBundler`, `UnimplementedDeployer`; 빈 결과로 성공하지 않는다.
- **타깃 이름은 정규 트리플**: 별칭(`windows` 등)은 `Platforms.normalizeTarget` 으로 정규화하고,
  `build/crossenv/<트리플>` 같은 디렉터리 이름에도 트리플을 쓴다.
- **마커는 (system, machine) 쌍으로 비교**: `uv` 가 마커 문자열을 다시 쓰기 때문.
- **`resource` 번들은 디렉터리**: 압축은 `toolchain` 의 일.

## 열린 질문

1. ~~3.13.0 모바일 배포판의 SHA-256 고정~~ **필요 없음 (2026-10-04):** 지원 범위가 CPython 3.15 이상,
   free-threaded 전용이다 (python-multiplatform #158, 기준 3.15t, PEP 803 `abi3t`). 3.13.0·3.14.7 항목은 제거했다 (#72). `cp313` 태그는 대상 인터프리터에서 유도하는 방식으로 바뀌었다 (기본 `cp315t`).
2. ~~WASM 을 첫 릴리스 범위에 넣을 것인가~~ **결정 (2026-10-04):** 넣는다.
3. ~~`build` 가 번들까지 할 것인가~~ **결정 (메인테이너 사양서 `spec.md`, 686b1ad):** `build` 가 번들을
   인자로 받는다 (`build <package> source [<bundle type>]`, `build <package> resource`). `bundle` 명령은 없다.
4. ~~`build --target` 별칭·생략 시 경로 불일치~~ **질문이 아니라 결함:** 위 결정 사항 "타깃 이름은 정규 트리플"
   대로 `build` 가 `Platforms.normalizeTarget` 으로 정규화해야 한다 (SPEC *Package build* Limitation).
5. ~~`deploy` 대상 서버~~ **고를 문제가 아니었다 (2026-10-04):** 라이브러리는 PyPI, 앱은 FastTrack.
6. ~~루트 `pyproject.toml` 의 Python 래퍼로 PyPI 배포를 할 것인가.~~ **결정 (2026-10-03):** 한다. 플랫폼마다 네이티브 바이너리를 담은 휠을 `publish-pypi.yml` 이 올린다 (#52).
7. ~~`README.md` 의 배지와 `scripts/build-native.sh` 가 없는 것을 가리킨다.~~ **해결 (2026-10-03, #58):**
   README 를 SPEC 과 가이드 기준으로 다시 썼다 (PyPI 페이지가 된다).
