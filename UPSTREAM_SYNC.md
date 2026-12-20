# Personal DroidPod Fork — Security & Manual Update Workflow

이 저장소는 원본(`HyunSeob/droidpod`)의 공급망 위협(계정 탈취, 악성 코드 삽입, 무단 자동 업데이트 등)을 차단하기 위해 개인 계정(`raisiz442-svg/droidpod`)으로 Fork하여 직접 검증·빌드하는 용도입니다.

## 원본과 다른 보안 설정 (최소 수정)

1. **본인 전용 4096-bit 서명 키 사용**
   - GitHub Secrets(`ANDROID_KEYSTORE_B64` 등)에 저장된 개인 키스토어로만 APK를 서명합니다.
   - 원본 저장소에서 배포된 APK는 서명 키가 다르므로 안드로이드 OS 차원에서 덮어쓰기 설치가 불가능합니다.
2. **앱 자체 설치 권한 제거 (`android-app/AndroidManifest.xml`)**
   - `REQUEST_INSTALL_PACKAGES`, `UPDATE_PACKAGES_WITHOUT_USER_ACTION` 권한을 제거해 앱이 스스로 APK 설치를 요청하지 못하게 했습니다.
3. **원본 GitHub 업데이트 주소/인증서 연결 차단 (`UpdateRules.java`)**
   - 업데이트 참조 저장소를 `raisiz442-svg/droidpod`로, 고정 인증서 해시(`RELEASE_CERT`)를 본인 서명 인증서 SHA-256으로 변경했습니다.
4. **자동 스케줄 릴리스 / MCP Registry 배포 비활성화**
   - `.github/workflows/release.yml`의 일일 `cron` 스케줄과 `mcp_registry` 잡을 비활성화했고, 수동 빌드용 `build-personal-apk.yml` 워크플로를 추가했습니다.

## 원본 업데이트 검토 및 수동 반영 절차

1. **원본 최신 변경사항 가져오기 (병합 전, 코드 변경 없음)**
   ```bash
   git fetch upstream
   git log --oneline HEAD..upstream/main
   ```
2. **변경된 코드 보안 검토**
   ```bash
   git diff HEAD..upstream/main
   ```
   - Antigravity에게 "`d:\AI Tools\droidpod`에서 `upstream/main`의 새 커밋들을 보안 검토해 줘"라고 요청해 권한 추가, 외부 URL/통신, 네이티브/스크립트 변경, 워크플로 변경 등을 확인합니다.
3. **안전이 확인된 경우에만 수동 병합 & 푸시**
   ```bash
   git merge upstream/main
   git push origin main
   ```
4. **본인 서명 APK 빌드 & 수동 설치**
   - GitHub 저장소의 **Actions → Build Personal APK → Run workflow** 클릭
   - 빌드가 끝나면 Artifacts(`droidpod-personal-apk`)에서 서명된 `.apk`를 내려받아 휴대폰에 수동 설치합니다.
