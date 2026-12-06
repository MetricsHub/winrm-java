package org.metricshub.winrm;

/*-
 * ╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲
 * WinRM Java Client
 * ჻჻჻჻჻჻
 * Copyright (C) 2023 - 2026 MetricsHub
 * ჻჻჻჻჻჻
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 * ╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱╲╱
 */

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.metricshub.winrm.light.FakeWsmanResponses.commandResponse;
import static org.metricshub.winrm.light.FakeWsmanResponses.done;
import static org.metricshub.winrm.light.FakeWsmanResponses.envelope;
import static org.metricshub.winrm.light.FakeWsmanResponses.fault;
import static org.metricshub.winrm.light.FakeWsmanResponses.receiveResponse;
import static org.metricshub.winrm.light.FakeWsmanResponses.resourceCreated;
import static org.metricshub.winrm.light.FakeWsmanResponses.signalResponse;
import static org.metricshub.winrm.light.FakeWsmanResponses.stream;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.metricshub.winrm.exceptions.WinRMClientException;
import org.metricshub.winrm.exceptions.WinRMTimeoutException;
import org.metricshub.winrm.light.FakeWsmanServer;

/**
 * Client-side tests of {@link RemoteFile} against {@link FakeWsmanServer}: the scripted raw
 * output is passed on as it arrives, exit codes become the documented exceptions, and the request
 * settings reach the script. The scripts themselves run in
 * {@link RemoteFilesScriptTest}.
 */
class RemoteFileTest {

	private static final String DOMAIN = "FAKE";
	private static final String USER = "user";
	private static final String PASSWORD = "s3cret-Passw0rd";
	private static final String COMMAND_ID = "CMD-1";
	private static final String PATH = "C:\\Windows\\Temp\\collect.bin";

	private FakeWsmanServer server;

	@BeforeEach
	void startServer() throws Exception {
		server = new FakeWsmanServer(DOMAIN, USER, PASSWORD);
	}

	@AfterEach
	void stopServer() {
		server.close();
	}

	private WinRMClient client() {
		return WinRMClient.builder("127.0.0.1")
			.port(server.port())
			.credentials(DOMAIN + "\\" + USER, PASSWORD.toCharArray())
			.timeout(Duration.ofSeconds(10))
			.build();
	}

	private static String b64(final byte[] bytes) {
		return Base64.getEncoder().encodeToString(bytes);
	}

	private static String stdout(final byte[] bytes) {
		return stream("stdout", COMMAND_ID, bytes);
	}

	private static byte[] ascii(final String text) {
		return text.getBytes(StandardCharsets.US_ASCII);
	}

	/** Script a whole read: shell creation, command, the given Receive chunks (the last one completes), Signal. */
	private void enqueueRead(final int exitCode, final String stderr, final byte[]... chunks) {
		server.enqueue(200, envelope(resourceCreated("SHELL-1")));
		enqueueCommand(exitCode, stderr, chunks);
	}

	/** Script a command on the existing shell: command, the given Receive chunks (the last one completes), Signal. */
	private void enqueueCommand(final int exitCode, final String stderr, final byte[]... chunks) {
		server.enqueue(200, envelope(commandResponse(COMMAND_ID)));
		for (int i = 0; i < chunks.length; i++) {
			final boolean last = i == chunks.length - 1;
			final String streams = stdout(chunks[i])
				+ (last && stderr != null ? stream("stderr", COMMAND_ID, stderr.getBytes(StandardCharsets.UTF_8)) : "");
			server.enqueue(200, envelope(receiveResponse(streams, last ? done(COMMAND_ID, exitCode) : null)));
		}
		server.enqueue(200, envelope(signalResponse()));
	}

	/** The PowerShell script the client sent first, decoded from its -EncodedCommand. */
	private String sentScript() {
		final List<String> scripts = sentScripts();
		assertFalse(scripts.isEmpty(), "no PowerShell command sent");
		return scripts.get(0);
	}

	/** The PowerShell scripts the client sent, in order, decoded from their -EncodedCommand. */
	private List<String> sentScripts() {
		final Pattern encoded = Pattern.compile("-EncodedCommand ([A-Za-z0-9+/=]+)");
		return server.decryptedRequests()
			.stream()
			.map(encoded::matcher)
			.filter(Matcher::find)
			.map(m -> new String(Base64.getDecoder().decode(m.group(1)), StandardCharsets.UTF_16LE))
			.collect(Collectors.toList());
	}

	/** The probe output announcing the given content: its size (8 bytes, little-endian), then its SHA-256 digest. */
	private static byte[] probe(final byte[] content) throws Exception {
		return probe(content.length, content);
	}

	/** The probe output announcing the given size and the SHA-256 digest of the given content. */
	private static byte[] probe(final long size, final byte[] content) throws Exception {
		return ByteBuffer.allocate(RemoteFiles.PROBE_LENGTH)
			.order(ByteOrder.LITTLE_ENDIAN)
			.putLong(size)
			.put(MessageDigest.getInstance("SHA-256").digest(content))
			.array();
	}

	/** The files in the directory, sorted. */
	private static List<Path> files(final Path directory) throws IOException {
		try (Stream<Path> files = Files.list(directory)) {
			return files.sorted().collect(Collectors.toList());
		}
	}

	@Test
	void readBytesJoinsTheChunksWhereverTheyAreCut() {
		final byte[] content = new byte[300];
		for (int i = 0; i < content.length; i++) {
			content[i] = (byte) i;
		}
		// One block written by the host, cut in the middle by the protocol chunking, with an empty
		// Receive in between.
		enqueueRead(0, null, Arrays.copyOfRange(content, 0, 17), new byte[0], Arrays.copyOfRange(content, 17, 300));

		try (WinRMClient client = client()) {
			assertArrayEquals(content, client.file(PATH).readBytes());
		}
		final String script = sentScript();
		// The path travels base64-encoded: no quoting of caller input, whatever it contains.
		assertTrue(script.contains(b64(PATH.getBytes(StandardCharsets.UTF_8))), script);
		// Whole file from the start, capped one byte past the default maxBytes.
		assertTrue(script.contains("$n=[long]0;$l=[long]" + (RemoteFile.DEFAULT_MAX_BYTES + 1)), script);
	}

	@Test
	void rangeSettingsReachTheScript() {
		enqueueRead(0, null, ascii("tail"));
		try (WinRMClient client = client()) {
			assertEquals("tail", client.file(PATH).offset(-8192).length(1024).readText(StandardCharsets.US_ASCII));
		}
		assertTrue(sentScript().contains("$n=[long]-8192;$l=[long]1024"), sentScript());
	}

	@Test
	void openStreamHasNoCapAndReadsToTheEnd() throws Exception {
		enqueueRead(0, null, new byte[] { 1, 2, 3 }, new byte[] { 4, 5 });
		try (WinRMClient client = client(); InputStream in = client.file(PATH).openStream()) {
			assertArrayEquals(new byte[] { 1, 2, 3, 4, 5 }, in.readAllBytes());
		}
		assertTrue(sentScript().contains("$n=[long]0;$l=[long]-1"), sentScript());
	}

	@Test
	void readTextKeepsTheBomAndOpenReaderDecodesACharacterSplitAcrossChunks() throws Exception {
		enqueueRead(0, null, new byte[] { (byte) 0xEF, (byte) 0xBB, (byte) 0xBF, (byte) 0xC3, (byte) 0xA9 });
		try (WinRMClient client = client()) {
			assertEquals("\uFEFFé", client.file(PATH).readText(StandardCharsets.UTF_8));
		}

		// "é" is C3 A9: its two bytes arrive in two separate chunks.
		server.close();
		server = new FakeWsmanServer(DOMAIN, USER, PASSWORD);
		enqueueRead(0, null, new byte[] { 'a', (byte) 0xC3 }, new byte[] { (byte) 0xA9, 'b' });
		try (WinRMClient client = client(); BufferedReader reader = client.file(PATH).openReader(StandardCharsets.UTF_8)) {
			assertEquals("aéb", reader.readLine());
		}
	}

	@Test
	void theSizeCapIsSentToTheHostAndEnforced() {
		enqueueRead(0, null, new byte[] { 1, 2, 3, 4, 5 });
		try (WinRMClient client = client()) {
			final WinRMClientException e = assertThrows(
				WinRMClientException.class,
				() -> client.file(PATH).maxBytes(4).readBytes()
			);
			assertTrue(e.getMessage().contains("4-byte cap"), e.getMessage());
		}
		assertTrue(sentScript().contains("$l=[long]5"), sentScript());
	}

	@Test
	void aMissingFileFailsWhenTheStreamIsOpened() {
		enqueueRead(RemoteFiles.EXIT_NOT_FOUND, "Could not find file", new byte[0]);
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file(PATH);
			final WinRMClientException e = assertThrows(WinRMClientException.class, file::openStream);
			assertTrue(e.getMessage().contains("not found") && e.getMessage().contains(PATH), e.getMessage());
		}
	}

	@Test
	void exitCodesBecomeExplicitFailures() {
		assertTrue(RemoteFiles.failure(3, PATH, "h", "").getMessage().contains("sharing violation"));
		assertTrue(RemoteFiles.failure(4, PATH, "h", "").getMessage().contains("Access denied"));
		assertTrue(RemoteFiles.failure(5, PATH, "h", "").getMessage().contains("Constrained Language Mode"));
		assertTrue(RemoteFiles.failure(6, PATH, "h", "").getMessage().contains("is a directory"));
		assertTrue(RemoteFiles.failure(9009, PATH, "h", "").getMessage().contains("PowerShell is not available"));
		final String other = RemoteFiles.failure(1, PATH, "h", "  I/O device error  \n").getMessage();
		assertTrue(other.contains("exit code 1") && other.endsWith(": I/O device error"), other);
	}

	@Test
	void anExactLengthReadStillChecksTheExitCode() {
		// The host sends exactly the requested bytes, then fails (e.g. while closing the file):
		// readBytes() must drain to the end of the output instead of returning a full buffer.
		enqueueRead(1, "The device is not ready", new byte[] { 1, 2, 3 });
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file(PATH).length(3);
			final WinRMClientException e = assertThrows(WinRMClientException.class, file::readBytes);
			assertTrue(e.getMessage().contains("device is not ready"), e.getMessage());
		}
	}

	/** The 8-byte little-endian size that starts the output of a sized read, followed by the content. */
	private static byte[] sized(final long size, final byte[] content) {
		return ByteBuffer.allocate(RemoteFiles.SIZE_LENGTH + content.length)
			.order(ByteOrder.LITTLE_ENDIAN)
			.putLong(size)
			.put(content)
			.array();
	}

	@Test
	void readRangeReturnsTheBytesAndTheSizeWhereverTheChunksAreCut() throws Exception {
		final byte[] output = sized(1_234_567_890_123L, ascii("tail of the log"));
		// The size itself is cut in two by the protocol chunking.
		enqueueRead(0, null, Arrays.copyOfRange(output, 0, 3), Arrays.copyOfRange(output, 3, output.length));
		try (WinRMClient client = client()) {
			final RemoteFile.Range range = client.file(PATH).offset(-15).length(15).readRange();
			assertEquals("tail of the log", new String(range.bytes(), StandardCharsets.US_ASCII));
			assertEquals(1_234_567_890_123L, range.size());
		}
		final String script = sentScript();
		assertTrue(script.contains("$n=[long]-15;$l=[long]15;"), script);
		assertTrue(script.contains("[BitConverter]::GetBytes($s).CopyTo($b,0);$k=8;"), script);
		// The length is read once: the size reported is the one the negative offset counts from.
		assertEquals(script.indexOf("$f.Length"), script.lastIndexOf("$f.Length"), script);
		// Only the sized read writes the size.
		assertFalse(RemoteFiles.readScript(PATH, 0, -1).contains("CopyTo($b,0)"));
	}

	@Test
	void readRangeHonorsAnExplicitLengthOverTheCapButCapsAWholeRead() throws Exception {
		enqueueRead(0, null, sized(100, new byte[50]));
		try (WinRMClient client = client()) {
			final RemoteFile.Range range = client.file(PATH).maxBytes(10).length(100).readRange();
			assertEquals(50, range.bytes().length);
			assertEquals(100, range.size());
		}
		assertTrue(sentScript().contains("$l=[long]100;"), sentScript());

		server.close();
		server = new FakeWsmanServer(DOMAIN, USER, PASSWORD);
		enqueueRead(0, null, sized(100, new byte[11]));
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file(PATH).maxBytes(10);
			final WinRMClientException e = assertThrows(WinRMClientException.class, file::readRange);
			assertTrue(e.getMessage().contains("10-byte cap"), e.getMessage());
		}
		assertTrue(sentScript().contains("$l=[long]11;"), sentScript());
	}

	@Test
	void readRangeOfAnEmptyRangeStillReportsTheSize() throws Exception {
		enqueueRead(0, null, sized(42, new byte[0]));
		try (WinRMClient client = client()) {
			final RemoteFile.Range range = client.file(PATH).offset(42).readRange();
			assertEquals(0, range.bytes().length);
			assertEquals(42, range.size());
		}
	}

	@Test
	void readRangeOfAMissingFileThrowsNoSuchFileException() {
		enqueueRead(RemoteFiles.EXIT_NOT_FOUND, "Could not find file", new byte[0]);
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file(PATH);
			final NoSuchFileException e = assertThrows(NoSuchFileException.class, file::readRange);
			assertEquals(PATH, e.getFile());
			assertTrue(e.getReason().contains("not found"), e.getReason());
		}
	}

	@Test
	void readRangeRejectsAnOutputWithoutTheSize() {
		enqueueRead(0, null, new byte[] { 1, 2, 3 });
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file(PATH);
			final WinRMClientException e = assertThrows(WinRMClientException.class, file::readRange);
			assertTrue(e.getMessage().contains("Unexpected output"), e.getMessage());
		}
	}

	@Test
	void aPathTooLongForTheCommandLineIsRefusedBeforeAnythingIsSent() {
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file("C:\\" + "a".repeat(1550));
			final WinRMClientException e = assertThrows(WinRMClientException.class, file::readBytes);
			assertTrue(e.getMessage().contains("too long"), e.getMessage());
			// Just under the limit still fits: the script is not uploaded as a file.
			assertTrue(CommandRequest.encodePowerShell(RemoteFiles.readScript("C:\\" + "a".repeat(1500), -8192, 1)) != null);
			assertTrue(
				CommandRequest.encodePowerShell(RemoteFiles.readScript("C:\\" + "a".repeat(1440), -8192, 1, true)) != null
			);
		}
		assertEquals(0, server.decryptedRequests().size());
	}

	@Test
	void aFailureMidwayIsNotASilentlyShortRead() throws Exception {
		enqueueRead(1, "The device is not ready", new byte[] { 1, 2, 3 });
		try (WinRMClient client = client(); InputStream in = client.file(PATH).openStream()) {
			assertEquals(1, in.read());
			final WinRMClientException e = assertThrows(WinRMClientException.class, in::readAllBytes);
			assertTrue(e.getMessage().contains("device is not ready"), e.getMessage());
		}
	}

	@Test
	void digestIsLowercaseHex() {
		enqueueRead(0, null, new byte[] { (byte) 0xAB, 0x01, (byte) 0xFF });
		try (WinRMClient client = client()) {
			assertEquals("ab01ff", client.file(PATH).digest("SHA256"));
		}
		assertTrue(sentScript().contains("HashAlgorithm]::Create('SHA256')"), sentScript());
	}

	@Test
	void invalidSettingsAreRejectedLocally() {
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file(PATH);
			assertThrows(IllegalArgumentException.class, () -> file.length(-1));
			assertThrows(IllegalArgumentException.class, () -> file.maxBytes(-1));
			assertThrows(IllegalArgumentException.class, () -> file.maxBytes(Integer.MAX_VALUE));
			assertThrows(IllegalArgumentException.class, () -> file.digest("sha256; rm"));
			assertThrows(IllegalArgumentException.class, () -> client.file(" "));
		}
		assertEquals(0, server.decryptedRequests().size());
	}

	@Test
	void theBlockingTerminalsHonorTheWallClockTimeout() {
		server.enqueue(200, envelope(resourceCreated("SHELL-1"))).enqueue(200, envelope(commandResponse(COMMAND_ID)));
		server.enqueueDelayed(200, envelope(receiveResponse("", done(COMMAND_ID, 0))), 3_000);
		server.enqueue(200, envelope(signalResponse()));
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file(PATH).timeout(Duration.ofMillis(500));
			assertThrows(WinRMTimeoutException.class, file::readBytes);
		}
	}

	@Test
	void aStartRejectedByTheOperationQuotaIsRetried() {
		// The Command is rejected by the host's operation quota before anything runs: retried after 5 s.
		server.enqueue(200, envelope(resourceCreated("SHELL-1")))
			.enqueue(
				500,
				fault("2150859174", "The maximum number of concurrent operations for this user has been exceeded.")
			);
		enqueueCommand(0, null, ascii("ok"));
		try (WinRMClient client = client()) {
			assertEquals("ok", client.file(PATH).readText(StandardCharsets.US_ASCII));
		}
		assertEquals(2, sentScripts().size());
	}

	@Test
	void noQuotaRetryStartsAfterTheTimeout() throws Exception {
		// The first retry would start 5 s later, past the 3 s timeout of this stream: it is not attempted.
		server.enqueue(200, envelope(resourceCreated("SHELL-1")))
			.enqueue(
				500,
				fault("2150859174", "The maximum number of concurrent operations for this user has been exceeded.")
			);
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file(PATH).timeout(Duration.ofSeconds(3));
			final long start = System.nanoTime();
			final WinRMClientException e = assertThrows(WinRMClientException.class, file::openStream);
			assertTrue(e.getMessage().contains("2150859174"), e.getMessage());
			assertTrue(System.nanoTime() - start < 2_000_000_000L, "retried after its timeout");
		}
		assertEquals(1, sentScripts().size());
	}

	@Test
	void downloadReplacesADifferentLocalFile(@TempDir final Path directory) throws Exception {
		final byte[] content = "the new content".getBytes(StandardCharsets.US_ASCII);
		final Path local = Files.write(directory.resolve("copy.bin"), "previous".getBytes(StandardCharsets.US_ASCII));
		enqueueRead(0, null, probe(content));
		enqueueCommand(0, null, content);
		try (WinRMClient client = client()) {
			assertEquals(content.length, client.downloadFile(PATH, local));
		}
		assertArrayEquals(content, Files.readAllBytes(local));
		assertEquals(List.of(local), files(directory));
	}

	@Test
	void aReplacedFileKeepsItsPosixPermissions(@TempDir final Path directory) throws Exception {
		assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("posix"), "POSIX only");
		final Set<PosixFilePermission> ownerOnly = PosixFilePermissions.fromString("rw-------");
		final Path local = Files.write(directory.resolve("secret.conf"), "previous".getBytes(StandardCharsets.US_ASCII));
		Files.setPosixFilePermissions(local, ownerOnly);
		final byte[] content = "password=new".getBytes(StandardCharsets.US_ASCII);
		enqueueRead(0, null, probe(content));
		enqueueCommand(0, null, content);
		try (WinRMClient client = client()) {
			client.downloadFile(PATH, local);
		}
		assertArrayEquals(content, Files.readAllBytes(local));
		assertEquals(ownerOnly, Files.getPosixFilePermissions(local));
	}

	@Test
	void aStreamPathIsNotDownloadedIntoADirectory(@TempDir final Path directory) {
		// "a.txt:meta" and "b.txt:meta" would both land in <directory>/meta.
		try (WinRMClient client = client()) {
			final RemoteFile stream = client.file("C:\\reports\\a.txt:meta");
			assertThrows(IllegalArgumentException.class, () -> stream.downloadTo(directory));
			final RemoteFile driveRelative = client.file("C:a.txt");
			assertThrows(IllegalArgumentException.class, () -> driveRelative.downloadTo(directory));
		}
		assertEquals(0, server.decryptedRequests().size());
	}

	@Test
	void aSizeMismatchFailsEvenWhenTheDigestMatches(@TempDir final Path directory) throws Exception {
		final byte[] content = { 1, 2, 3 };
		enqueueRead(0, null, probe(999, content));
		enqueueCommand(0, null, content);
		final Path local = directory.resolve("copy.bin");
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file(PATH);
			final WinRMClientException e = assertThrows(WinRMClientException.class, () -> file.downloadTo(local));
			assertTrue(e.getMessage().contains("(3 bytes received, 999 expected)"), e.getMessage());
		}
		assertEquals(List.of(), files(directory));
	}

	@Test
	void aLongDestinationNameStillFitsTheStagingFile(@TempDir final Path directory) throws Exception {
		// 244 characters fit the 255-character (NTFS) and 255-byte (ext4) limits; with the
		// ".<random>.part" suffix appended, they would not.
		final byte[] content = { 1, 2, 3 };
		final Path local = directory.resolve("a".repeat(240) + ".bin");
		enqueueRead(0, null, probe(content));
		enqueueCommand(0, null, content);
		try (WinRMClient client = client()) {
			assertEquals(3, client.downloadFile(PATH, local));
		}
		assertArrayEquals(content, Files.readAllBytes(local));
	}

	@Test
	void publishingAndAbandoningExcludeEachOther(@TempDir final Path directory) throws Exception {
		final Path part = Files.write(directory.resolve("copy.bin.part"), new byte[] { 1 });
		final Path target = directory.resolve("copy.bin");

		final RemoteFile.Publication abandoned = new RemoteFile.Publication();
		assertTrue(abandoned.abandon());
		assertFalse(abandoned.publish(part, target));
		assertFalse(Files.exists(target));

		final RemoteFile.Publication published = new RemoteFile.Publication();
		assertTrue(published.publish(part, target));
		assertFalse(published.abandon());
		assertArrayEquals(new byte[] { 1 }, Files.readAllBytes(target));
	}

	@Test
	void downloadWritesTheVerifiedContent(@TempDir final Path directory) throws Exception {
		final byte[] content = new byte[300];
		for (int i = 0; i < content.length; i++) {
			content[i] = (byte) i;
		}
		enqueueRead(0, null, probe(content));
		enqueueCommand(0, null, Arrays.copyOfRange(content, 0, 150), Arrays.copyOfRange(content, 150, 300));
		final Path local = directory.resolve("copy.bin");
		try (WinRMClient client = client()) {
			// The range settings do not apply: the whole file is downloaded.
			assertEquals(content.length, client.file(PATH).offset(-10).length(5).downloadTo(local));
		}
		assertArrayEquals(content, Files.readAllBytes(local));
		assertEquals(List.of(local), files(directory));
		final List<String> scripts = sentScripts();
		assertTrue(scripts.get(0).contains("[BitConverter]::GetBytes($f.Position)"), scripts.get(0));
		assertTrue(scripts.get(1).contains("$n=[long]0;$l=[long]-1"), scripts.get(1));
	}

	@Test
	void anIdenticalLocalFileIsNotDownloadedAgain(@TempDir final Path directory) throws Exception {
		final byte[] content = "already here".getBytes(StandardCharsets.US_ASCII);
		final Path local = Files.write(directory.resolve("copy.bin"), content);
		enqueueRead(0, null, probe(content));
		try (WinRMClient client = client()) {
			assertEquals(0, client.downloadFile(PATH, local));
		}
		// The probe only.
		assertEquals(1, sentScripts().size());
		assertArrayEquals(content, Files.readAllBytes(local));
	}

	@Test
	void aDirectoryDestinationReceivesTheRemoteFileName(@TempDir final Path directory) throws Exception {
		final byte[] content = { 1, 2, 3 };
		enqueueRead(0, null, probe(content));
		enqueueCommand(0, null, content);
		try (WinRMClient client = client()) {
			assertEquals(3, client.downloadFile(PATH, directory));
		}
		assertArrayEquals(content, Files.readAllBytes(directory.resolve("collect.bin")));
	}

	@Test
	void aDigestMismatchFailsWithoutWritingTheDestination(@TempDir final Path directory) throws Exception {
		// The file changed between the probe and the read.
		enqueueRead(0, null, probe("expected".getBytes(StandardCharsets.US_ASCII)));
		enqueueCommand(0, null, ascii("modified"));
		final Path local = directory.resolve("copy.bin");
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file(PATH);
			final WinRMClientException e = assertThrows(WinRMClientException.class, () -> file.downloadTo(local));
			assertTrue(e.getMessage().contains("Integrity check failed"), e.getMessage());
		}
		assertEquals(List.of(), files(directory));
	}

	@Test
	void aMalformedProbeIsReported(@TempDir final Path directory) {
		enqueueRead(0, null, new byte[] { 1, 2, 3 });
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file(PATH);
			final WinRMClientException e = assertThrows(WinRMClientException.class, () -> file.downloadTo(directory));
			assertTrue(e.getMessage().contains("Unexpected output while probing"), e.getMessage());
		}
	}

	@Test
	void aLocalWriteFailureNamesTheDownload(@TempDir final Path directory) throws Exception {
		// The destination's "directory" is a regular file.
		final Path local = Files.write(directory.resolve("not-a-directory"), new byte[0]).resolve("copy.bin");
		enqueueRead(0, null, probe(new byte[] { 1 }));
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file(PATH);
			final WinRMClientException e = assertThrows(WinRMClientException.class, () -> file.downloadTo(local));
			assertTrue(e.getMessage().startsWith("Download of " + PATH + " from 127.0.0.1 failed: "), e.getMessage());
			assertTrue(e.getCause() instanceof IOException, String.valueOf(e.getCause()));
		}
	}

	@Test
	void aTimeoutMidTransferLeavesTheDestinationAsItWas(@TempDir final Path directory) throws Exception {
		final byte[] content = new byte[1000];
		final byte[] previous = "previous".getBytes(StandardCharsets.US_ASCII);
		final Path local = Files.write(directory.resolve("copy.bin"), previous);
		enqueueRead(0, null, probe(content));
		server.enqueue(200, envelope(commandResponse(COMMAND_ID)))
			.enqueue(200, envelope(receiveResponse(stdout(new byte[600]), null)))
			.enqueueDelayed(200, envelope(receiveResponse(stdout(new byte[400]), done(COMMAND_ID, 0))), 4_000)
			.enqueue(200, envelope(signalResponse()));
		try (WinRMClient client = client()) {
			final RemoteFile file = client.file(PATH).timeout(Duration.ofSeconds(2));
			final WinRMTimeoutException e = assertThrows(WinRMTimeoutException.class, () -> file.downloadTo(local));
			assertTrue(e.getMessage().contains("600 of 1000 bytes transferred"), e.getMessage());
			assertArrayEquals(previous, Files.readAllBytes(local));

			// The abandoned transfer stops at its next step, deleting its temporary file — and even
			// with all the content received by then, it never replaces the destination.
			final long deadline = System.nanoTime() + 10_000_000_000L;
			while (!files(directory).equals(List.of(local))) {
				assertTrue(System.nanoTime() < deadline, () -> "Temporary file left behind: " + directory);
				Thread.sleep(50);
			}
		}
		assertArrayEquals(previous, Files.readAllBytes(local));
	}
}
