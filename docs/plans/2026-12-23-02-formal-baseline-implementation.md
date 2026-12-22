# S07 정식 기준선 자동화 구현 계획

[측정 규칙](../specs/baseline.md)에 따라 정식 측정 절차를 자동화한다. 이번 검증 범위는 실행 계획과 짧은 점검이다.

1. RED 단계에서 `performance/test_baseline.py`로 18개 조합, 실행별 격리, 워밍업 실패, 반복 집계, 미완료·점검 결과 제외를 검증한다.
2. GREEN 단계에서 `performance/baseline.py`에 실행 계획, 독립 스택, 환경 기록과 결과 집계를 구현한다. `performance/pilot.py`의 실행·수집·대조를 재사용한다.
3. REFACTOR 단계에서 공통 스택 수명 주기와 판정 로직을 정리하고 예비 측정의 기본값을 유지한다. README와 측정 규칙에 결과 해석 방법을 기록한다.

`python3 -B -m unittest discover -s performance`와 `python3 -B performance/baseline.py --dry-run`으로 계획과 판정을 확인한다. `python3 -B performance/baseline.py --smoke`로 양쪽 DB에서 워밍업과 본 구간의 거래 대조, 자원 수집, 스택 정리를 검증한다. 18회 정식 측정은 별도로 진행한다.
