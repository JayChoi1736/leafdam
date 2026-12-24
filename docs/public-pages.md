# 공개용 페이지: 개인정보 처리방침과 탈퇴 요청

앱 없이 브라우저로 여는 정적 페이지다. 원본은 `docs/`에 있고, 빌드가 문의 주소를 넣어 `build/public-pages/`에 만든다.

| 원본 | 내용 |
| --- | --- |
| [privacy-policy.html](privacy-policy.html) | 개인정보 처리방침. 3절에서 탈퇴 요청 페이지로 연결한다 |
| [withdrawal-request.html](withdrawal-request.html) | 앱을 삭제했거나 열 수 없는 사용자의 탈퇴 요청 방법, 지우는 것, 백업 보존 기간 |

## 빌드

탈퇴 요청을 받을 주소를 환경 변수 `LEAFDAM_CONTACT_EMAIL`로 넘긴다. 운영자가 승인한 주소만 쓴다. 저장소에는 넣지 않는다.

```sh
LEAFDAM_CONTACT_EMAIL=<승인한 주소> python3 scripts/build_public_pages.py
open build/public-pages/withdrawal-request.html
```

- 주소가 비어 있거나 이메일 주소 형식이 아니면 종료 코드 1로 실패하고 `LEAFDAM_CONTACT_EMAIL`을 알려 준다. 이전에 만든 `build/public-pages/`도 지운다. 시험용 주소로 만든 페이지를 실수로 게시하지 않게 하기 위해서다.
- 게시할 때는 `build/public-pages/`의 두 파일을 같은 디렉터리에 올린다. `docs/`의 원본에는 주소 대신 `{{LEAFDAM_CONTACT_EMAIL}}`이 있으므로 그대로 게시하지 않는다.

## 게시하기 전에

- 두 페이지는 공개 전 초안이다. 운영자가 내용을 검토하고 승인한 뒤 초안 안내를 지우고 게시한다. 빌드는 페이지의 내용을 검사하지 않는다.
- 삭제 대상이나 백업 기간이 바뀌면 두 페이지를 함께 고친다. 근거는 [withdrawal.md](withdrawal.md)와 [supabase-hosted.md](supabase-hosted.md)의 "백업"이다.

## 테스트

`python3 scripts/build_public_pages_test.py`. 임시 디렉터리에서 빌드해 요청 링크의 주소·제목·본문, 페이지 사이의 링크, 빈 주소와 잘못된 주소의 실패를 확인한다. 마지막 줄이 `ALL PASS`이고, 실패가 있으면 exit 1이다. CI에서는 실행하지 않는다.
