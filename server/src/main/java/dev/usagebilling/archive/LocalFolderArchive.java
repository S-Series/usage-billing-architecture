package dev.usagebilling.archive;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 폴더에 쌓는 원본 보관소. 압축한 JSON 줄 파일을 날짜 폴더 아래에 둔다.
 *
 * <pre>
 * raw/2026/12/22/p03-00000000000000000000-00000000000000004999.jsonl.gz
 * offsets/p03
 * </pre>
 */
@Component
public class LocalFolderArchive implements RawArchive {

	private final Path root;

	public LocalFolderArchive(@Value("${app.archive.dir}") String dir) {
		this.root = Path.of(dir).toAbsolutePath().normalize();
	}

	@Override
	public long nextOffset(int partition) {
		Path marker = marker(partition);
		try {
			return Files.exists(marker) ? Long.parseLong(Files.readString(marker).trim()) : 0;
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	@Override
	public void append(int partition, long firstOffset, long lastOffset, Map<LocalDate, List<String>> linesByDate) {
		try {
			String name = "p%02d-%020d-%020d.jsonl.gz".formatted(partition, firstOffset, lastOffset);
			for (var entry : linesByDate.entrySet()) {
				Path dir = dateDir(entry.getKey());
				Files.createDirectories(dir);
				Path temp = dir.resolve(name + ".tmp");
				write(temp, entry.getValue());
				replace(temp, dir.resolve(name));
			}
			// 파일을 모두 쓴 뒤에 다음 위치를 옮긴다.
			Path marker = marker(partition);
			Files.createDirectories(marker.getParent());
			Path temp = marker.resolveSibling(marker.getFileName() + ".tmp");
			Files.writeString(temp, Long.toString(lastOffset + 1));
			replace(temp, marker);
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/**
	 * 임시 파일을 제자리로 옮긴다. Windows에서는 누가 그 파일을 읽고 있는 순간에 덮어쓰기가 거절된다
	 * (현황 조회가 위치 파일을 읽는 순간과 겹칠 수 있다). 잠깐 뒤에 다시 하면 되므로 몇 번 더 해 본다.
	 */
	private static void replace(Path temp, Path target) throws IOException {
		for (int attempt = 1;; attempt++) {
			try {
				Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
				return;
			}
			catch (java.nio.file.AccessDeniedException e) {
				if (attempt >= 40) {
					throw e;
				}
				try {
					Thread.sleep(25);
				}
				catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					throw e;
				}
			}
		}
	}

	@Override
	public List<LocalDate> dates() {
		Path raw = root.resolve("raw");
		if (!Files.isDirectory(raw)) {
			return List.of();
		}
		try (Stream<Path> paths = Files.walk(raw, 3)) {
			return paths.filter(p -> raw.relativize(p).getNameCount() == 3 && Files.isDirectory(p)).map(p -> {
				Path rel = raw.relativize(p);
				return LocalDate.of(Integer.parseInt(rel.getName(0).toString()),
						Integer.parseInt(rel.getName(1).toString()), Integer.parseInt(rel.getName(2).toString()));
			}).sorted().toList();
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	@Override
	public void forEachLine(LocalDate date, Consumer<String> line) {
		for (Path file : files(date)) {
			try (BufferedReader reader = new BufferedReader(
					new InputStreamReader(new GZIPInputStream(Files.newInputStream(file)), StandardCharsets.UTF_8))) {
				String l;
				while ((l = reader.readLine()) != null) {
					line.accept(l);
				}
			}
			catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}
	}

	@Override
	public long sizeBytes() {
		if (!Files.isDirectory(root)) {
			return 0;
		}
		try (Stream<Path> paths = Files.walk(root)) {
			return paths.filter(Files::isRegularFile).mapToLong(p -> p.toFile().length()).sum();
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/**
	 * 시연용. 보관한 이벤트를 모두 지운다. 구역별 다음 위치는 그대로 두어, 큐의 예전 이벤트를 다시 보관하지 않는다.
	 * @return 지운 파일 수
	 */
	public long clearRaw() {
		Path raw = root.resolve("raw");
		if (!Files.isDirectory(raw)) {
			return 0;
		}
		long files = 0;
		try (Stream<Path> paths = Files.walk(raw)) {
			for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
				if (Files.isRegularFile(p)) {
					files++;
				}
				Files.delete(p);
			}
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return files;
	}

	/**
	 * 시연용. 조건에 맞는 줄을 보관소에서 뺀다. 가상 고객의 대량 전송 기록을 지울 때만 쓴다.
	 * @return 뺀 줄 수
	 */
	public long removeLines(Predicate<String> remove) {
		long removed = 0;
		for (LocalDate date : dates()) {
			for (Path file : files(date)) {
				List<String> kept = new ArrayList<>();
				long before = removed;
				try (BufferedReader reader = new BufferedReader(new InputStreamReader(
						new GZIPInputStream(Files.newInputStream(file)), StandardCharsets.UTF_8))) {
					String l;
					while ((l = reader.readLine()) != null) {
						if (remove.test(l)) {
							removed++;
						}
						else {
							kept.add(l);
						}
					}
				}
				catch (IOException e) {
					throw new UncheckedIOException(e);
				}
				if (removed == before) {
					continue;
				}
				// 읽던 파일을 닫은 뒤에 바꿔 놓는다. 열려 있는 파일은 Windows에서 덮어쓸 수 없다.
				try {
					Path temp = file.resolveSibling(file.getFileName() + ".tmp");
					write(temp, kept);
					replace(temp, file);
				}
				catch (IOException e) {
					throw new UncheckedIOException(e);
				}
			}
		}
		return removed;
	}

	private List<Path> files(LocalDate date) {
		Path dir = dateDir(date);
		if (!Files.isDirectory(dir)) {
			return List.of();
		}
		try (Stream<Path> paths = Files.list(dir)) {
			return paths.filter(p -> p.getFileName().toString().endsWith(".jsonl.gz")).sorted().toList();
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static void write(Path file, List<String> lines) throws IOException {
		try (BufferedWriter writer = new BufferedWriter(
				new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(file)), StandardCharsets.UTF_8))) {
			for (String l : lines) {
				writer.write(l);
				writer.write('\n');
			}
		}
	}

	private Path dateDir(LocalDate date) {
		return root.resolve("raw")
			.resolve("%04d".formatted(date.getYear()))
			.resolve("%02d".formatted(date.getMonthValue()))
			.resolve("%02d".formatted(date.getDayOfMonth()));
	}

	private Path marker(int partition) {
		return root.resolve("offsets").resolve("p%02d".formatted(partition));
	}
}
