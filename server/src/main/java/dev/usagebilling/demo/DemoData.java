package dev.usagebilling.demo;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 시연에 쓸 호출 기록 파일을 고른다. 정해 준 파일(내려받은 원본)이 있으면 그것을, 없으면 저장소에 든 표본을 쓴다.
 * 표본은 BurstGPT(CC BY 4.0) 1번 파일의 첫 30일에서 4줄마다 한 줄을 뽑아 시각, 모델, 토큰 수만 남긴 것이다.
 */
final class DemoData {

	private static final String[] SAMPLE = { "demo-data/burstgpt-sample.csv", "server/demo-data/burstgpt-sample.csv" };

	private DemoData() {
	}

	static Path resolve(String configured) {
		if (configured != null && !configured.isBlank() && Files.isRegularFile(Path.of(configured))) {
			return Path.of(configured);
		}
		for (String sample : SAMPLE) {
			if (Files.isRegularFile(Path.of(sample))) {
				return Path.of(sample);
			}
		}
		return configured == null || configured.isBlank() ? null : Path.of(configured);
	}

	static boolean isSample(Path file) {
		return file != null && file.getFileName().toString().contains("sample");
	}
}
