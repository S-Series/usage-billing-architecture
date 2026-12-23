# 시연용 호출 기록 표본

`burstgpt-sample.csv`는 공개 데이터 **BurstGPT**에서 뽑은 표본입니다.

| 항목 | 내용 |
|---|---|
| 원본 | BurstGPT v2.0의 `BurstGPT_1.csv` (https://github.com/HPMLL/BurstGPT) |
| 만든 사람 | Yuxin Wang 외. "BurstGPT: A Real-World Workload Dataset to Optimize LLM Serving Systems", KDD '25, doi:10.1145/3711896.3737413 |
| 라이선스 | CC BY 4.0 (https://creativecommons.org/licenses/by/4.0/) |
| 바꾼 점 | 첫 30일(739,605줄)에서 4줄마다 한 줄을 뽑아 184,902줄로 줄였습니다. 열은 `Timestamp, Model, Request tokens, Response tokens`만 남겼고, 시각은 초 단위 정수로 적었습니다. 값은 바꾸지 않았습니다 |

원본에는 대화 원문과 고객 정보가 없고, 이 표본에도 없습니다. 시연에서 고객은 가상으로 배정합니다.

원본 파일을 `data/burstgpt/BurstGPT_1.csv`에 두면 표본 대신 원본을 씁니다. 받는 방법은 `docs/05-scenario-data.md` 1장에 있습니다.
