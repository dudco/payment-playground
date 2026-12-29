# S07 커넥션 풀 크기 비교 구현 계획

[비교 조건](../specs/baseline.md#hikaricp-최대-커넥션-수-비교)에 따라 다른 설정은 고정하고 HikariCP의 최대 커넥션 수만 바꾼다.

1. RED 단계에서 `performance/test_baseline.py`에 기본값 10, 선택값 20, 잘못된 입력 거절, 실제 풀 크기 불일치 시 중단 검증을 추가한다.
2. GREEN 단계에서 `compose.baseline.yaml`, `performance/baseline.py`, `performance/pilot.py`에 인자 전달, 실측 확인과 결과 기록을 구현한다.
3. REFACTOR 단계에서 기본 실행 계획 18회와 기존 점검 모드를 유지하는지 검사한다. 두 DB에서 같은 목표를 선택하고 단일 실행 안에서는 풀 크기를 고정한다.

`python3 -B -m unittest discover -s performance`와 `python3 -B performance/baseline.py --dry-run --pool-size 20`으로 검증한다. Docker 실험에서는 10개·20개 각각의 설정과 HikariCP 지표가 일치하는지 확인하고, 미실행·정합성·지연을 같은 기준으로 판정한다.
