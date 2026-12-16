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

처음에는 Comma UI만 재생합니다. 설정에서 Multiview를 켜면 사용 가능한
UI, Wide Road, Narrow Road를 독립적으로 연결합니다. Driver Monitoring은
별도의 기기별 권한과 현재 송신기 로컬 동의가 필요하며 기본 차단됩니다.
독립 송신기는 Driver 소스를 열지 않습니다. Dev 내장 송신기에서는 기기별 cabin cam 승인 후에도 소스와 인코더 여유가 있어야 합니다.
용량이나 소스가 부족한 카드는 가려집니다.

권한 거부(403)는 해당 화면에만 적용됩니다. 소스나 용량 부족(503)은 해당
영상만 최대 32초의 지수 백오프로 재시도합니다. 앱이 포커스를 잃거나
백그라운드로 전환하면 수신기를 닫습니다. 화면은 디코더 표시 크기에 맞춰
비율을 유지합니다. 수신기는 각 공개 피드의 완전한 H.264 접근 단위,
Surface 출력, `TextureView` 갱신을 Android 단조 시계로 구분합니다.
물리 패널 표시나 장치 간 종단 지연 측정은 아닙니다.

오래된 화면은 가립니다. UI·도로 피드의 실제 표시 프레임이 있고
재연결 또는 정체 상태일 때에만 최대 3초 동안 흐리게 처리한 정지 화면과
경과 시간을 표시할 수 있습니다. Driver, 권한 거부, 인증·신뢰 실패 또는
공유 중지에는 정지 화면을 유지하지 않습니다. 새 세대의 실제 갱신이
확인될 때까지 영상을 다시 표시하지 않습니다.

첫 연결은 설정의 **Pair another device** 또는 첫 화면의 탐색에서
시작합니다. 여러 사설 경로 또는 송신기가 있으면 의도한 항목을 고릅니다.
UDP 탐색은 같은 사설 경로의 주소 힌트만 제공하며 신뢰를 등록하지 않습니다.
송신기 MICI의 **pair device**에서 발급한 4자리 PIN을 입력하고
**Pair and connect**를 누릅니다. PIN은 120초 동안 유효하고 최대 5회
시도할 수 있으며 한 번 사용하면 폐기됩니다. 이전 8자리 및 Gen5W/Browser
분리 PIN 방식은 현재 등록 방식이 아닙니다.

앱은 최초 연결에서 선택한 주소의 자체 서명 TLS 인증서 유효기간,
서명, 서버 용도와 IP SAN을 확인한 뒤 그 리프를 고정합니다. 이 확인은
최초 송신기의 신원을 독립적으로 입증하지 못하므로 첫 연결에는 중간자
공격 위험이 있습니다. 신뢰할 수 있는 사설 네트워크에서 MICI 소유자와
대상 송신기를 확인하세요. 이후에는 고정된 인증서와 호스트명, 같은
사설 인터페이스·서브넷을 검증한 뒤에만 자격 증명을 전송합니다. 인증서가
바뀌면 명시적으로 다시 페어링해야 합니다. 반환된 기기별 자격 증명은
Android Keystore로 보호합니다. 기본 권한은 UI와 전방 영상이며 운전자
영상은 기기별 권한과 별도 로컬 동의를 모두 요구합니다. MICI에서 권한을
철회할 수 있습니다.

브라우저는 자체 HTTPS 신뢰 저장소에서 송신기 인증서 또는 발급자를
신뢰해야 합니다. Gen5W의 최초 고정은 브라우저의 인증서 오류를
해결하지 않습니다. 브라우저 자격 증명은 현재 페이지 메모리에만 남습니다.

## Local build

Install Android platform 35 and Build Tools 35.0.0 on the build runner.
Use the selected ABI's `libcomma_receiver.so` and `android-elf.json`
from the maintained JNI validation artifact. From the repository root:

```sh
bash scripts/build_webrtc_product_candidate.sh \
  armeabi-v7a /tmp/jni-artifact/libcomma_receiver.so \
  /tmp/jni-artifact/android-elf.json 0.2.0-preview.5 10 \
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
