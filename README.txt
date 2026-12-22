[빌드]  필요: JDK 25
1. https://fabricmc.net/develop/template 에서 26.4.1 템플릿을 받습니다.
2. 템플릿의 gradlew, gradlew.bat, gradle 폴더를 이 폴더에 복사합니다.
3. ./gradlew build   (윈도우: gradlew build)
4. build/libs/pathmaker-1.1.0+26.4.1.jar 를 Fabric API와 함께 mods 폴더에 넣습니다.

[사용]
/pathmaker                  도움말
/pathmaker start [x y z]    좌표를 안 쓰면 조준한 블록 (없으면 발밑)
/pathmaker end [x y z]
/pathmaker mood forest|village|cherry|ruins|desert|snow
/pathmaker add [x y z]      경유점 추가 (시작에서 끝 방향 순서대로)
/pathmaker undo             마지막 경유점 삭제
/pathmaker hud              재료 오버레이 켜기/끄기
/pathmaker reroll | materials | clear

평평한 칸 = 지면을 그 블록으로 교체, 상자 = 그 자리에 설치 (올바른 블록을 놓으면 사라짐)
흙길(dirt path)은 흙을 놓고 삽으로 우클릭.
