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

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import org.metricshub.winrm.exceptions.WinRMClientException;
import org.metricshub.winrm.exceptions.WinRMTimeoutException;

/**
 * A file or directory on the remote host, obtained with {@link WinRMClient#file(String)}: read a
 * file's content — whole, as a byte range, or as a stream — download it to a local file, or
 * compute its digest, get its properties ({@link #info()}, {@link #exists()}), or {@link #list()} a
 * directory. Nothing is sent until a terminal ({@link #readBytes()}, {@link #readRange()},
 * {@link #readText(Charset)}, {@link #openStream()}, {@link #openReader(Charset)}, {@link #downloadTo(Path)},
 * {@link #digest(String)}, {@link #info()}, {@link #exists()}) is called.
 *
 * <pre>{@code
 * byte[] content = client.file("C:\\Windows\\Temp\\collect.bin").readBytes();
 *
 * // The last 8 KiB of a log: one seek, no scan
 * String tail = client.file("D:\\logs\\huge.log").offset(-8192).readText(StandardCharsets.UTF_8);
 *
 * try (BufferedReader reader = client.file("D:\\logs\\huge.log").openReader(StandardCharsets.UTF_8)) {
 * 	reader.lines().filter(l -> l.contains("ERROR")).forEach(System.out::println);
 * }
 * }</pre>
 * <p>
 * The content travels through the WinRM connection itself (no SMB, no extra port): a small
 * PowerShell script on the host writes the file's raw bytes to its standard output stream, past
 * any text conversion, so every byte arrives as stored whatever the remote console code page. It
 * is designed for configuration files, logs and small data files — <b>not a bulk transport</b>:
 * the WinRM service forwards a command's output at about 2 MB/s, far slower than SMB. The host
 * needs PowerShell (2.0 or later) in {@code FullLanguage} mode.
 * <p>
 * The file is opened with a share mode that tolerates other writers, so a log being written by a
 * running service can be read, and lets them rename or delete it, so a read never blocks a log
 * rotation; a file held with an exclusive lock (e.g. {@code pagefile.sys})
 * fails with a sharing violation. A read writes nothing on the host: its script travels on the
 * command line, which limits the path to about 1,500 characters (fewer with non-Latin
 * characters) — a longer path fails before anything is sent. Ranges are <b>byte</b> ranges, and
 * reads are not snapshots: a
 * file that grows or shrinks between two reads is read as it is at each read.
 * <p>
 * A request is not thread-safe; configure it and call its terminals from one thread.
 */
@SuppressFBWarnings(value = "AT_NONATOMIC_64BIT_PRIMITIVE", justification = "A request is not thread-safe (documented): it is configured, "
	+ "then used, from one thread; a blocking terminal's worker only starts after the configuration")
public final class RemoteFile {

	/** Default cap of {@link #readBytes()} and {@link #readText(Charset)}: 64 MiB. */
	public static final long DEFAULT_MAX_BYTES = 64L * 1024 * 1024;

	/** The largest byte array the JVM reliably allocates. */
	private static final long MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8L;

	/**
	 * How much of the destination's name a download's staging file keeps: 64 UTF-16 units are at
	 * most 192 bytes in UTF-8, so {@code <name>.<random>.part} stays under the 255-byte limit.
	 */
	private static final int MAX_PART_PREFIX_LENGTH = 64;

	private final WinRMClient client;
	private final String path;
	private long offset;
	private long length = -1;
	private long maxBytes = DEFAULT_MAX_BYTES;
	private Duration timeout;

	/**
	 * Create the request.
	 *
	 * @param client the client the file is read through
	 * @param path the path of the file on the remote host
	 */
	RemoteFile(final WinRMClient client, final String path) {
		Utils.checkNonBlank(path, "path");
		this.client = client;
		this.path = path;
		this.timeout = client.defaultTimeout();
	}

	/**
	 * Get the path of the file on the remote host.
	 *
	 * @return the path, as given to {@link WinRMClient#file(String)}
	 */
	public String path() {
		return path;
	}

	/**
	 * Start reading at the given byte position instead of the beginning of the file. A
	 * <b>negative</b> offset counts from the end: {@code offset(-n)} starts at
	 * {@code max(0, size - n)}, the size being read by the same remote invocation that seeks (so a
	 * growing log is tailed from its current end); a file shorter than {@code n} is read whole. An
	 * offset past the end of the file reads nothing — it is not an error. Applies to every read
	 * terminal, not to {@link #downloadTo(Path)} or {@link #digest(String)}.
	 *
	 * @param offset the byte position; negative counts from the end of the file
	 * @return this request
	 */
	public RemoteFile offset(final long offset) {
		this.offset = offset;
		return this;
	}

	/**
	 * Read at most the given number of bytes (from the {@link #offset(long)}, once resolved)
	 * instead of reading to the end of the file. A length beyond the end of the file reads what
	 * exists; a zero length reads nothing. Applies to every read terminal, not to
	 * {@link #downloadTo(Path)} or {@link #digest(String)}.
	 *
	 * @param length how many bytes to read at most (zero or more)
	 * @return this request
	 * @throws IllegalArgumentException when the length is negative
	 */
	public RemoteFile length(final long length) {
		if (length < 0) {
			throw new IllegalArgumentException("length must not be negative.");
		}
		this.length = length;
		return this;
	}

	/**
	 * Set the size cap of {@link #readBytes()} and {@link #readText(Charset)}, which hold the whole
	 * content in memory: reading more than the cap fails instead of risking an
	 * {@link OutOfMemoryError}. Defaults to {@link #DEFAULT_MAX_BYTES} (64 MiB). The cap is also
	 * sent to the host, so no more than one byte past it is ever transferred. For larger content,
	 * use {@link #openStream()}, which reads with bounded memory and has no cap.
	 *
	 * @param maxBytes the largest content accepted, in bytes
	 * @return this request
	 * @throws IllegalArgumentException when the cap is negative or exceeds the largest possible
	 *         byte array
	 */
	public RemoteFile maxBytes(final long maxBytes) {
		if (maxBytes < 0 || maxBytes >= MAX_ARRAY_SIZE) {
			throw new IllegalArgumentException("maxBytes must be between 0 and " + (MAX_ARRAY_SIZE - 1) + ".");
		}
		this.maxBytes = maxBytes;
		return this;
	}

	/**
	 * Override the client's timeout for this request. For the blocking terminals
	 * ({@link #readBytes()}, {@link #readRange()}, {@link #readText(Charset)}, {@link #downloadTo(Path)},
	 * {@link #digest(String)}, {@link #info()}, {@link #exists()}) it is a wall-clock deadline for
	 * the whole operation; for {@link #openStream()} and
	 * {@link #openReader(Charset)} it is an <i>inactivity</i> timeout, the longest silence
	 * tolerated from the host between two chunks of content.
	 *
	 * @param timeout the timeout (at least one millisecond)
	 * @return this request
	 */
	public RemoteFile timeout(final Duration timeout) {
		this.timeout = WinRMClient.checkPositive(timeout, "timeout");
		return this;
	}

	/**
	 * Read the content (the whole file, or the configured range) into memory, byte-exact: nothing
	 * is converted, and a byte order mark is kept.
	 *
	 * @return the content
	 * @throws WinRMClientException when the content exceeds {@link #maxBytes(long)}, or the file
	 *         cannot be read (not found, a directory, access denied, sharing violation, PowerShell
	 *         unavailable or constrained)
	 * @throws WinRMTimeoutException when the timeout elapses first
	 */
	public byte[] readBytes() {
		final long requested = length < 0 ? maxBytes + 1 : Math.min(length, maxBytes + 1);
		return blocking(() -> {
			try (InputStream in = open(requested, false)) {
				return readContent(in, requested, true);
			}
		});
	}

	/**
	 * Read the content (the whole file, or the configured range) into memory, byte-exact, together
	 * with the length of the file when the read opened it — one remote invocation. Comparing that
	 * size with the position a previous read ended at tells whether a log grew, stayed as it was, or
	 * was truncated (or replaced by a file still smaller than that position), without a separate
	 * {@link #info()}. A replacement that already grew past the position looks like growth: telling
	 * them apart takes another check, such as a hash of the first bytes.
	 * <p>
	 * An explicit {@link #length(long)} bounds the read, whatever {@link #maxBytes(long)}: reading
	 * a range never fails on the cap. Without a length, the read goes to the end of the file and is
	 * capped like {@link #readBytes()}.
	 *
	 * @return the content and the size of the file
	 * @throws NoSuchFileException when the file, or its directory, does not exist
	 * @throws WinRMClientException when the content exceeds {@link #maxBytes(long)} (no length
	 *         set), or the file cannot be read (a directory, access denied, sharing violation,
	 *         PowerShell unavailable or constrained)
	 * @throws WinRMTimeoutException when the timeout elapses first
	 */
	public Range readRange() throws NoSuchFileException {
		final long requested = length < 0 ? maxBytes + 1 : Math.min(length, MAX_ARRAY_SIZE);
		try {
			return blocking(() -> {
				try (InputStream in = open(requested, true)) {
					final byte[] size = in.readNBytes(RemoteFiles.SIZE_LENGTH);
					if (size.length != RemoteFiles.SIZE_LENGTH) {
						throw new WinRMClientException(
							String.format("Unexpected output while reading remote file %s on %s", path, client.hostname())
						);
					}
					return new Range(
						readContent(in, requested, length < 0),
						ByteBuffer.wrap(size).order(ByteOrder.LITTLE_ENDIAN).getLong()
					);
				}
			});
		} catch (final RemoteFiles.NotFoundException e) {
			final NoSuchFileException notFound = new NoSuchFileException(path, null, e.getMessage());
			notFound.initCause(e);
			throw notFound;
		}
	}

	/**
	 * Read at most {@code requested} bytes of a content stream, then drain it.
	 *
	 * @param in the content stream
	 * @param requested how many bytes to read at most, as sent to the host
	 * @param capped whether more than {@link #maxBytes(long)} bytes is a failure
	 * @return the content
	 */
	private byte[] readContent(final InputStream in, final long requested, final boolean capped) throws IOException {
		final byte[] content = in.readNBytes((int) requested);
		if (capped && content.length > maxBytes) {
			throw new WinRMClientException(
				String.format(
					"Remote file %s on %s exceeds the %d-byte cap of readBytes(): raise maxBytes(...), read a range, or use openStream()",
					path,
					client.hostname(),
					maxBytes
				)
			);
		}
		// A read that filled exactly the requested length stops short of the end of the stream:
		// drain it (the host sends nothing past the length) so the script's exit code is still
		// checked and a late failure is not reported as a successful read.
		in.transferTo(OutputStream.nullOutputStream());
		return content;
	}

	/**
	 * Read the content (the whole file, or the configured range) into memory and decode it with the
	 * given charset — no guessing, no default. This method strips nothing: a byte order mark is
	 * handled exactly as the given charset's decoder handles it — {@code UTF-8} keeps it (as
	 * {@code U+FEFF}), while {@code UTF-16} consumes it to detect the byte order. A range boundary
	 * may split a multibyte character, which then
	 * decodes to {@code U+FFFD} at the edges, like any malformed input.
	 *
	 * @param charset the charset the file is encoded with
	 * @return the decoded content
	 * @throws WinRMClientException when the content exceeds {@link #maxBytes(long)}, or the file
	 *         cannot be read
	 * @throws WinRMTimeoutException when the timeout elapses first
	 */
	public String readText(final Charset charset) {
		Utils.checkNonNull(charset, "charset");
		return new String(readBytes(), charset);
	}

	/**
	 * Open the content (the whole file, or the configured range) as a stream, passed on as it
	 * arrives: memory is bounded by one protocol response, not by the file, and there is no size
	 * cap. The file is opened before this method returns, so a file that cannot be read fails here;
	 * a failure midway is reported by {@code read()} (never as a silently short read).
	 * <p>
	 * <b>The stream must be closed</b> — use try-with-resources. It holds the client's connection
	 * until it reaches its end or is closed; closing it early stops the remote read. Failures are
	 * reported through the unchecked {@link WinRMClientException} hierarchy, including from
	 * {@code read()}. The timeout is an inactivity timeout (see {@link #timeout(Duration)}).
	 *
	 * @return the content stream, to use with try-with-resources
	 * @throws WinRMClientException when the file cannot be read
	 * @throws WinRMTimeoutException when the host does not answer in time
	 */
	public InputStream openStream() {
		return open(length, false);
	}

	/**
	 * Open the content (the whole file, or the configured range) as a character stream decoded
	 * with the given charset: {@link #openStream()} behind an {@link InputStreamReader}, with the
	 * same lifecycle — <b>close it</b>. Like {@link #readText(Charset)}, it strips nothing: a byte
	 * order mark is handled as the given charset's decoder handles it.
	 *
	 * @param charset the charset the file is encoded with
	 * @return the reader, to use with try-with-resources
	 * @throws WinRMClientException when the file cannot be read
	 * @throws WinRMTimeoutException when the host does not answer in time
	 */
	public BufferedReader openReader(final Charset charset) {
		Utils.checkNonNull(charset, "charset");
		return new BufferedReader(new InputStreamReader(openStream(), charset));
	}

	/**
	 * Download the whole file to a local file — the counterpart of
	 * {@link WinRMClient#uploadFile(Path, String)}, with the same guarantees:
	 * <ul>
	 * <li><b>verified</b>: the host first reports the size and the SHA-256 digest of the file, and
	 * the received bytes must match both, so the local file is exactly one version of the remote
	 * file, never a mix of two: a change that reaches bytes not transferred yet fails the download;
	 * <li><b>no wasted transfer</b>: when the local file already has that digest, nothing is
	 * transferred;
	 * <li><b>atomic</b>: the content goes to a temporary file next to the destination
	 * ({@code <name>.<random>.part}), which is flushed to disk, then moved onto the destination in
	 * one step. The destination is never seen truncated: a failure or a timeout leaves it as it
	 * was, and the temporary file is deleted as the transfer stops. A replaced file keeps its POSIX
	 * permissions; on Windows, the new file gets the permissions the directory gives new files.
	 * </ul>
	 * When {@code localFile} is an existing directory, the file is written into it under its remote
	 * name, like {@code cp} — so the remote name must not contain a colon (an alternate data stream,
	 * or a drive-relative path): name the local file explicitly for those. The destination's
	 * directory is created when needed. Memory is bounded
	 * whatever the size of the file. The {@link #offset(long)}, {@link #length(long)} and
	 * {@link #maxBytes(long)} settings do not apply.
	 * <p>
	 * The timeout is a wall-clock deadline for the whole download, and the transfer runs at about
	 * 1.8 MB/s: a large file needs a raised {@link #timeout(Duration)}. A deadline that fires while
	 * the verified file is being moved onto the destination lets that move complete: the download
	 * then succeeds. Downloads are not resumable — one that fails or times out starts over.
	 *
	 * @param localFile the local file to write, or an existing directory to write the file into
	 * @return the number of bytes transferred: the size of the file, or 0 when the local file
	 *         already had the same content
	 * @throws WinRMClientException when the file cannot be read, the integrity check fails, or the
	 *         local file cannot be written
	 * @throws WinRMTimeoutException when the timeout elapses first; the message tells how much was
	 *         transferred
	 * @throws IllegalArgumentException when {@code localFile} is a directory and the remote name
	 *         contains a colon
	 */
	public long downloadTo(final Path localFile) {
		Utils.checkNonNull(localFile, "localFile");
		final AtomicLong size = new AtomicLong(-1);
		final AtomicLong transferred = new AtomicLong();
		final Publication publication = new Publication();
		try {
			return blocking(() -> {
				try {
					return download(localFile, size, transferred, publication);
				} catch (final IOException e) {
					throw new WinRMClientException(
						String.format("Download of %s from %s failed: %s", path, client.hostname(), e),
						e
					);
				}
			});
		} catch (final WinRMClientException e) {
			// The deadline, or an interruption, may fire while the worker moves the verified file
			// into place: that move then completes, and so does the download.
			if (!publication.abandon()) {
				return transferred.get();
			}
			if (!(e instanceof WinRMTimeoutException)) {
				throw e;
			}
			throw new WinRMTimeoutException(
				String.format(
					"Download of %s from %s timed out after %s, %s: raise the timeout for large files",
					path,
					client.hostname(),
					timeout,
					size.get() < 0
						? "while the host computed its digest"
						: transferred.get() + " of " + size.get() + " bytes transferred"
				),
				e
			);
		}
	}

	/**
	 * Probe the size and the digest of the remote file, skip the transfer when the local file
	 * already has that digest, else stream the file into a temporary file next to the destination,
	 * verify it, flush it to disk, and move it onto the destination.
	 *
	 * @param localFile the local file, or an existing directory to write the file into
	 * @param size receives the size of the remote file, for the timeout message
	 * @param transferred counts the bytes transferred, for the timeout message
	 * @param publication decides between moving the file into place and abandoning the download
	 * @return the number of bytes transferred
	 */
	private long download(
		final Path localFile,
		final AtomicLong size,
		final AtomicLong transferred,
		final Publication publication
	) throws IOException, NoSuchAlgorithmException {
		final Path target = Files.isDirectory(localFile) ? localFile.resolve(localName()) : localFile;

		final ByteBuffer probe;
		try (InputStream in = RemoteFiles.open(client, path, RemoteFiles.probeScript(path), timeout)) {
			probe = ByteBuffer.wrap(in.readAllBytes()).order(ByteOrder.LITTLE_ENDIAN);
		}
		if (probe.remaining() != RemoteFiles.PROBE_LENGTH) {
			throw new WinRMClientException(
				String.format("Unexpected output while probing remote file %s on %s", path, client.hostname())
			);
		}
		size.set(probe.getLong());
		final byte[] digest = new byte[probe.remaining()];
		probe.get(digest);

		final boolean replacing = Files.isRegularFile(target);
		if (replacing && Files.size(target) == size.get()) {
			try (InputStream in = Files.newInputStream(target)) {
				if (MessageDigest.isEqual(copy(in, OutputStream.nullOutputStream(), new AtomicLong()), digest)) {
					return 0;
				}
			}
		}
		// A replaced file keeps its POSIX permissions (a 0600 file must not become 0644). The staging
		// file is created with them: set afterward, a reader could open it in between and keep its
		// descriptor. Windows has no such mode bits.
		final Set<PosixFilePermission> permissions = replacing
			&& target.getFileSystem().supportedFileAttributeViews().contains("posix")
				? Files.getPosixFilePermissions(target)
				: null;
		final FileAttribute<?>[] attributes = permissions == null
			? new FileAttribute<?>[0]
			: new FileAttribute<?>[]
			{ PosixFilePermissions.asFileAttribute(permissions) };

		final Path absolute = target.toAbsolutePath();
		final Path directory = absolute.getParent();
		final Path name = absolute.getFileName();
		if (directory == null || name == null) {
			// A root that is not a directory, e.g. a drive with no media
			throw new NoSuchFileException(target.toString());
		}
		// Not unconditionally: before Java 21, createDirectories() rejects an existing symbolic link
		// to a directory (e.g. /tmp on macOS).
		if (!Files.isDirectory(directory)) {
			Files.createDirectories(directory);
		}
		// The name is cut so the staging name fits the file-name limits (255 UTF-16 units on NTFS,
		// 255 bytes on ext4) whatever the length of the destination's name.
		final Path part = directory.resolve(
			ShellFileCopy.truncateAtCodePoint(name.toString(), MAX_PART_PREFIX_LENGTH) + "."
				+ Long.toHexString(ThreadLocalRandom.current().nextLong()) + ".part"
		);
		try {
			try (
				InputStream in = RemoteFiles.open(client, path, RemoteFiles.readScript(path, 0, -1), timeout);
				FileChannel out = FileChannel
					.open(part, EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), attributes)) {
				if (permissions != null) {
					// The umask can only have narrowed the creation mode: restore the exact permissions.
					Files.setPosixFilePermissions(part, permissions);
				}
				final byte[] received = copy(in, Channels.newOutputStream(out), transferred);
				if (transferred.get() != size.get() || !MessageDigest.isEqual(received, digest)) {
					throw new WinRMClientException(
						String.format(
							"Integrity check failed after downloading %s from %s to %s (%d bytes received, %d expected): "
								+ "the file changed during the transfer, or its content was corrupted",
							path,
							client.hostname(),
							target,
							transferred.get(),
							size.get()
						)
					);
				}
				out.force(true);
			}
			if (!publication.publish(part, target)) {
				// The caller already reported the failure: the destination must stay as it was.
				throw new CancellationException("Download abandoned by its deadline");
			}
			return transferred.get();
		} catch (final IOException | RuntimeException e) {
			try {
				Files.deleteIfExists(part);
			} catch (final IOException ignored) {
				// Best effort: the failure that triggered the cleanup matters more
			}
			throw e;
		}
	}

	/**
	 * The name of the file in a local destination directory: the last element of the remote path.
	 *
	 * @return the name
	 * @throws IllegalArgumentException when the name contains a colon: an alternate data stream
	 *         ({@code a.txt:meta}), whose name alone would collide with other streams, or a
	 *         drive-relative path ({@code C:a.txt}), which a Windows client resolves outside the
	 *         directory
	 */
	private String localName() {
		final String name = path.substring(Math.max(path.lastIndexOf('\\'), path.lastIndexOf('/')) + 1);
		if (name.indexOf(':') >= 0) {
			throw new IllegalArgumentException(
				String.format(
					"Remote path %s is an alternate data stream or drive-relative: give the local file name, not a directory",
					path
				)
			);
		}
		return name;
	}

	/**
	 * Copy a stream with bounded memory, counting the bytes copied.
	 *
	 * @param in the stream to copy
	 * @param out where to copy it
	 * @param copied counts the bytes copied
	 * @return the SHA-256 digest of the bytes copied
	 */
	private static byte[] copy(final InputStream in, final OutputStream out, final AtomicLong copied)
		throws IOException, NoSuchAlgorithmException {
		final MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
		final byte[] buffer = new byte[RemoteFiles.BLOCK_SIZE];
		for (int n = in.read(buffer); n != -1; n = in.read(buffer)) {
			sha256.update(buffer, 0, n);
			out.write(buffer, 0, n);
			copied.addAndGet(n);
		}
		return sha256.digest();
	}

	/**
	 * Compute the digest of the whole file on the host — nothing but the digest is transferred.
	 * The {@link #offset(long)} and {@link #length(long)} settings do not apply.
	 *
	 * @param algorithm {@code MD5}, {@code SHA1}, {@code SHA256}, {@code SHA384} or {@code SHA512}
	 * @return the digest, as lowercase hexadecimal
	 * @throws IllegalArgumentException when the algorithm is not supported
	 * @throws WinRMClientException when the file cannot be read
	 * @throws WinRMTimeoutException when the timeout elapses first
	 */
	public String digest(final String algorithm) {
		Utils.checkNonNull(algorithm, "algorithm");
		final String script = RemoteFiles.digestScript(path, algorithm);
		return blocking(() -> {
			try (InputStream in = RemoteFiles.open(client, path, script, timeout)) {
				final StringBuilder hex = new StringBuilder();
				for (final byte b : in.readAllBytes()) {
					hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
				}
				return hex.toString();
			}
		});
	}

	/**
	 * Get the properties of the file or directory: size, timestamps, attributes. A path that does
	 * not exist is not an error: the result is empty. The {@link #offset(long)} and
	 * {@link #length(long)} settings do not apply.
	 *
	 * @return the properties, or empty when the path does not exist
	 * @throws WinRMClientException when the properties cannot be read (access denied, invalid
	 *         path, PowerShell unavailable or constrained)
	 * @throws WinRMTimeoutException when the timeout elapses first
	 */
	public Optional<RemoteFileInfo> info() {
		final String script = RemoteFiles.infoScript(path);
		return blocking(() -> {
			final RemoteProcess process = RemoteFiles.start(client, path, script, timeout);
			try {
				final RemoteFileInfo info = process.stdout()
					.lines()
					.filter(line -> !line.isBlank())
					.map(line -> RemoteFiles.parseEntry(line.strip()))
					.reduce((first, last) -> last)
					.orElse(null);
				return RemoteFiles.finish(process, path, client.hostname(), true) == 0
					? Optional.ofNullable(info)
					: Optional.<RemoteFileInfo>empty();
			} finally {
				process.close();
			}
		});
	}

	/**
	 * Tell whether the file or directory exists: {@code info().isPresent()}.
	 *
	 * @return {@code true} when the path exists
	 * @throws WinRMClientException when the path cannot be checked (e.g. access denied)
	 * @throws WinRMTimeoutException when the timeout elapses first
	 */
	public boolean exists() {
		return info().isPresent();
	}

	/**
	 * Prepare the listing of this path, a directory: set its filters, then call
	 * {@link RemoteDirectoryListing#execute()} or {@link RemoteDirectoryListing#stream()}. The
	 * timeout of this request, when set, carries over.
	 *
	 * <pre>{@code
	 * RemoteFileList logs = client.file("C:\\inetpub\\logs").list().glob("*.log").recursive().execute();
	 * }</pre>
	 *
	 * @return the listing request
	 */
	public RemoteDirectoryListing list() {
		return new RemoteDirectoryListing(client, path).timeout(timeout);
	}

	/**
	 * Start the remote read of the configured offset and the given length ({@code -1}: to the end),
	 * preceded by the size of the file when {@code sized}.
	 */
	private InputStream open(final long readLength, final boolean sized) {
		return RemoteFiles.open(client, path, RemoteFiles.readScript(path, offset, readLength, sized), timeout);
	}

	/** The result of {@link #readRange()}: the bytes read and the size of the file. */
	@SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "An immutable-by-contract "
		+ "result handed over once: copying a content of up to 2 GiB would double the memory")
	public static final class Range {

		private final byte[] bytes;
		private final long size;

		private Range(final byte[] bytes, final long size) {
			this.bytes = bytes;
			this.size = size;
		}

		/**
		 * Get the bytes read, byte-exact.
		 *
		 * @return the content (the array itself, not a copy)
		 */
		public byte[] bytes() {
			return bytes;
		}

		/**
		 * Get the length of the file when the read opened it, before seeking (a negative offset
		 * counts from it). A file that grows during the read can yield bytes past this size.
		 *
		 * @return the size of the file, in bytes
		 */
		public long size() {
			return size;
		}
	}

	private <T> T blocking(final Callable<T> task) {
		return RemoteFiles.blocking(client, path, timeout, task);
	}

	/**
	 * Decides, once, between the worker moving a download's verified file into place and the
	 * caller abandoning the download when its deadline fires, so the outcome the caller reports
	 * always matches the destination: a move in progress completes before the caller decides.
	 */
	static final class Publication {

		private boolean abandoned;
		private boolean published;

		/**
		 * Move the verified file onto the destination, unless the download was abandoned.
		 *
		 * @param part the verified staging file
		 * @param target the destination
		 * @return whether the file was moved onto the destination
		 * @throws IOException when the move fails
		 */
		synchronized boolean publish(final Path part, final Path target) throws IOException {
			if (!abandoned) {
				Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
				published = true;
			}
			return published;
		}

		/**
		 * Abandon the download, unless its file was already moved onto the destination.
		 *
		 * @return whether the download was abandoned
		 */
		synchronized boolean abandon() {
			abandoned = !published;
			return abandoned;
		}
	}
}
