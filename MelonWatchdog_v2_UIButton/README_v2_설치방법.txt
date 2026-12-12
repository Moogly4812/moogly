[Melon Watchdog v2 - 하단 플레이어 재생 버튼 자동 클릭 버전]

* 변경점: 상단 알림창을 전혀 사용하지 않고, 오디오 재생 상태(AudioManager.isMusicActive)만 감시한 뒤
  멈춤 지속 시 멜론 앱을 실행하여 하단 미니 플레이어의 '재생' 버튼을 직접 클릭합니다.
* 앱 화면 안에 '3. 즉시 동작 테스트' 버튼이 있어 감시 시작 전에 동작을 바로 확인할 수 있습니다.

[GitHub로 APK 뽑는 순서]
1. 이 ZIP 파일의 압축을 풉니다.
2. GitHub(https://github.com) -> 우측 상단 '+' -> 'New repository' -> 이름(예: melon-watchdog-v2) 입력 후 생성.
3. 'uploading an existing file' 클릭 후 압축 푼 폴더 안의 내용물 전체(.github, app, build.gradle.kts 등)를 드래그 앤 드롭 -> 'Commit changes'.
4. 상단 'Actions' 탭 -> 초록색 체크 완료 후 하단 Artifacts의 'MelonWatchdog-v2-APK' 다운로드.
5. 압축 안의 app-debug.apk를 뮤뮤플레이어 창에 드래그 앤 드롭하여 설치.
