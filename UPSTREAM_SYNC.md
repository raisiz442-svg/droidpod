# Personal DroidPod Fork — Security & Self-Update Workflow

이 저장소는 원본(`HyunSeob/droidpod`)의 공급망 위협(계정 탈취, 악성 코드 삽입, 무단 업데이트 등)을 차단하면서, **최초 1회 설치 이후에는 본인 GitHub 릴리스를 통해 앱 안에서 편하게 자체 업데이트**할 수 있도록 구성되어 있습니다.

## 원본과 다른 보안 설정 (최소 수정)

1. **본인 전용 4096-bit 서명 키 사용**
   - GitHub Secrets(`ANDROID_KEYSTORE_B64` 등)에 저장된 개인 키스토어로만 APK를 서명합니다.
   - 원본 저장소에서 배포된 APK는 서명 키가 다르므로 안드로이드 OS 및 앱 내부 검증 단계에서 절대 설치되지 않습니다.
2. **자체 업데이트 출처를 본인 저장소·본인 인증서로 고정 (`UpdateRules.java`)**
   - 업데이트 주소(`RELEASES`)를 `https://github.com/raisiz442-svg/droidpod/releases`로, 고정 인증서(`RELEASE_CERT`)를 본인 서명 인증서 SHA-256으로 변경했습니다.
   - 앱은 원본 저장소(`HyunSeob/droidpod`)에 일절 접속하지 않으며, 오직 내가 검증해서 올린 본인 저장소의 릴리스만 앱 내에서 업데이트합니다.
3. **자동 스케줄 릴리스 / MCP Registry 배포 비활성화**
   - `.github/workflows/release.yml`의 일일 `cron` 스케줄과 `mcp_registry` 잡을 비활성화했고, 수동 빌드·릴리스용 `build-personal-apk.yml` 워크플로를 추가했습니다.

## 원본 업데이트 검토 및 반영 절차

1. **원본 최신 변경사항 가져오기 (내 코드에 아직 반영 안 됨)**
   ```bash
   git fetch upstream
   git log --oneline HEAD..upstream/main
   ```
2. **변경된 코드 보안 검토**
   ```bash
   git diff HEAD..upstream/main
   ```
   - Antigravity에게 "`d:\AI Tools\droidpod`에서 `upstream/main`의 새 커밋들을 보안 검토해 줘"라고 요청해 권한 추가, 외부 URL/통신, 네이티브/스크립트 변경, 워크플로 변경 등을 확인합니다.
3. **안전이 확인된 경우에만 병합 & 푸시**
   ```bash
   git merge upstream/main
   git push origin main
   ```
4. **본인 GitHub에 릴리스 빌드 올리기**
   - GitHub 저장소의 **Actions → Build Personal APK → Run workflow** 클릭 (`publish_release` 기본 체크됨)
   - 빌드가 끝나면 `raisiz442-svg/droidpod/releases`에 `vX.Y.Z` 릴리스(`droidpod-vX.Y.Z.apk` + `SHA256SUMS.txt`)가 올라갑니다.
5. **휴대폰 앱 안에서 간편 업데이트**
   - DroidPod 앱을 열고(또는 **Settings → Updates → Check now**) 새 버전 알림이 뜨면 **Update** 버튼을 누르기만 하면 됩니다. (Android 13+에서도 제한된 설정이 풀리지 않고 기존 로그인·설정이 그대로 유지됩니다.)
