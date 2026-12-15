# Unsigned maintained WebRTC product candidate

This separate source set uses the installed app ID
`io.github.dltkddnr04.commamirror` and HMG-API launch component
`com.nemesis.viewer.MainActivity`.

앱이 사용할 수 있는 영역이 1920×720이면 왼쪽 레일은 144px, 중앙 영상은
1296×688px, 오른쪽 카드 세 개는 폭 432px, 높이 219/218/219px입니다.
간격과 바깥 여백은 16px입니다. 영상은 원래 비율로 맞추며 제목과 상태는
영상 위 배지에 표시합니다. 화면이 작아 터치 영역을 확보할 수 없으면
레일과 중앙 영상으로 전환합니다. Android와 차량이 관리하는 영역에는 그리지 않습니다.

`ProductPaneGeometry`가 화면 분할을, `MiciUi`가 공용 위젯과 색상·글꼴을
관리합니다. 제품과 에뮬레이터는 동일한 시작 테마와 MICI 자산을 씁니다.
원본과 라이선스는 [NOTICE](assets/mici/NOTICE.txt)에 기록했습니다.

처음에는 Comma UI만 재생합니다. 왼쪽 도구 모음에서 **Enable live road
thumbnails**를 선택하면 UI, Wide Road, Narrow Road가 각각 독립적으로
연결됩니다. 운전자 영상은 MICI에서 이 Gen5W 등록 기기에 운전자 영상
권한을 부여하고 송신기의 로컬 동의를 켠 상태에서만 받을 수 있습니다.
기본 영상 선택에서 **Driver Monitoring**을 고르거나 같은 메뉴의
**Start driver preview**를 선택해 운전자 영상을 요청합니다. 별도의
뷰어 선택에 따라 기본 영상 한 개와 미리보기 세 개를 동시에 열 수 있으며,
Activity가 교체되는 동안에도 디코더는 최대 네 개만 사용합니다.

권한 거부(403)는 해당 화면만 가리고 사용자가 다시 요청할 때까지 대기합니다.
소스나 용량 부족(503)은 해당 영상만 최대 32초의 지수 백오프로 재시도합니다.
앱이 포커스를 잃거나 백그라운드로 전환하면 모든 수신기를 닫습니다.
화면에 마지막 영상이 표시된 후 새 프레임이 들어오지 않으면 해당 화면을
가립니다. 영상은 디코더의 표시 크기에 맞춰 비율을 유지합니다.
For each public feed the receiver keeps separate counts for complete H.264
access units received, access units that yielded decoder output for the
Surface, and `TextureView` update callbacks. These use the Android monotonic clock and are
not a physical panel scanout measurement or cross-device end-to-end latency.
The app keeps the cover up until a current-generation texture update arrives;
it also blanks and recreates a feed if decoder output no longer reaches the
texture, with bounded per-feed retry backoff. A Surface stall does not restart
or block sibling feeds.

The connection dialog preloads the last private IP and port. Import the local
`viewer-enrollment.json` export to fill the address and public certificate, or
enter them manually. The certificate text area stays hidden unless the user
explicitly chooses manual entry; importing the export displays a short loaded
state instead of a screen-filling PEM block. The local document chooser does
not filter by MIME label because Android storage providers may mislabel JSON;
the bounded parser still requires the exact schema, private endpoint, matching
certificate SAN, and explicit user confirmation. The user then types the current eight-digit one-time PIN
issued by the sender's **Gen5W enrollment** control in the local MICI panel and
clicks **Pair and connect**. Browser enrollment PINs are separate and rejected
by the Android client. The app submits the PIN and its fixed `gen5w` client
class over TLS 1.2+ to the exact `/v1/pair` endpoint using enrolled
certificate trust, then stores the returned per-device credential encrypted
with an Android Keystore RSA key. It never displays, logs, or copies that
credential; Android backup is disabled. **Discover on local network** probes the sole eligible private
IPv4 broadcast route, or asks the user to select one if several distinct
routes exist. It sends at most three v2 directed queries with fresh nonces,
800 ms per reply window, and a short retry pause after a temporary socket
failure. Overlapping subnets on different interfaces or a changed route are
not probed implicitly. A reply can suggest only a same-subnet private IPv4
address; it does not authenticate, enroll, broadcast credentials or set the
endpoint automatically. The expected HTTPS port is fixed at 8769. The user
must review the suggested address and still import/verify the sender
certificate and enter an active PIN. Android TLS verifies the enrolled trust
and endpoint address. The initial public certificate still has to reach the
head unit through a protected local transfer and be selected once; removing
that out-of-band trust step would require a separate, reviewed trust-bootstrap
protocol. A browser page needs a separately issued **Browser
enrollment** PIN and gets a distinct sender-side device ID and credential; the
browser credential remains in page memory until disconnect or page close.
Both enrollments start with UI-only permission and can be revoked independently
in MICI. The sender binds each PIN to the locally selected client class; this
is an owner-approved enrollment purpose, not hardware attestation of the
client model.
ICE binds to the route-selected private local interface and accepts the
enrolled sender's UDP host address. The previous preview's IP and port are
never used to open cleartext or JPEG connections.

Gen5W에서 네 개의 스트림을 동시에 디코딩할 수 있는지는 실기기 검증이
필요합니다. 송신 용량이나 디코더가 부족하면 해당 화면은 가려진 상태를
유지합니다.

The maintained sender accepts only v2 discovery on UDP 8770, on the enrolled
interface and subnet, and only advertises the canonical HTTPS port 8769. A
missing sender, noncanonical port, unavailable safe route, or AP-filtered
broadcast leaves discovery unsuccessful. For a known WebRTC sender, enter its
HTTPS address and port manually in those cases.

## Local build

Install Android platform 35 and Build Tools 35.0.0 on the build runner.
Use the selected ABI's `libcomma_receiver.so` and `android-elf.json`
from the maintained JNI validation artifact. From the repository root:

```sh
bash scripts/build_webrtc_product_candidate.sh \
  armeabi-v7a /tmp/jni-artifact/libcomma_receiver.so \
  /tmp/jni-artifact/android-elf.json 0.2.0-preview.2 7 \
  /tmp/CommaMirrorWebRtc-unsigned.apk
```

The target includes an explicit list of shared Java files. It excludes the
diagnostic activity, instrumentation, synthetic input and legacy WebRTC SDK.
Packaging checks the native library against its audit hash, APK package and
launcher, API level, permissions and DEX contents. It does not sign or install
the APK. The expected build verifier marker is
`UNSIGNED_WEBRTC_PRODUCT_CANDIDATE_PASS`.

Host checks compile the same Java source set with official API 19 stubs and
exercise connection, aspect-fit, canonical card order, pane geometry, bounded
thumbnail admission, and session lifecycle:

```sh
bash android/webrtc-product/run-host.sh /path/to/android-19/android.jar
python3 -m unittest discover -s tests -p test_webrtc_product_candidate.py -v
```

The API 19 source-level geometry checks do not replace a rendered emulator
capture. Android emulator visual review, parked Gen5W display-density/layout
validation, simultaneous decoder capability, and update/rollback evidence are
still required before hardware acceptance. See
[release evidence](../../docs/webrtc-jni-validation.md).
