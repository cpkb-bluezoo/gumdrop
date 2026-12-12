/*
 * RFC2047EncoderTest.java
 * Copyright (C) 2025 Chris Burdess
 *
 * This file is part of gumdrop, a multipurpose Java server.
 * For more information please visit https://www.nongnu.org/gumdrop/
 *
 * gumdrop is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * gumdrop is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with gumdrop.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.mime.rfc2047;

import org.junit.Test;
import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;

/**
 * Unit tests for Rfc2047Encoder.
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class RFC2047EncoderTest {

	// ========== containsNonAscii tests ==========

	@Test
	public void testContainsNonAsciiTrue() {
		byte[] data = "Caf\u00e9".getBytes(StandardCharsets.UTF_8);
		assertTrue(Rfc2047Encoder.containsNonAscii(data));
	}

	@Test
	public void testContainsNonAsciiFalse() {
		byte[] data = "Hello World".getBytes(StandardCharsets.US_ASCII);
		assertFalse(Rfc2047Encoder.containsNonAscii(data));
	}

	@Test
	public void testContainsNonAsciiEmpty() {
		assertFalse(Rfc2047Encoder.containsNonAscii(new byte[0]));
	}

	@Test
	public void testContainsNonAsciiRange() {
		byte[] data = "Hello Caf\u00e9 World".getBytes(StandardCharsets.UTF_8);
		// Only check the "Hello " part (first 6 bytes)
		assertFalse(Rfc2047Encoder.containsNonAscii(data, 0, 6));
		// Check from "Caf" + U+00E9 onwards
		assertTrue(Rfc2047Encoder.containsNonAscii(data, 6, data.length));
	}

	// ========== getEncodingForData tests ==========

	@Test
	public void testGetEncodingForASCII() {
		// Mostly ASCII should prefer Q-encoding
		byte[] data = "Hello World".getBytes(StandardCharsets.US_ASCII);
		assertEquals("Q", Rfc2047Encoder.getEncodingForData(data));
	}

	@Test
	public void testGetEncodingForMostlyNonASCII() {
		// Mostly non-ASCII should prefer B-encoding
		byte[] data = "\u65e5\u672c\u8a9e\u30c6\u30b9\u30c8".getBytes(StandardCharsets.UTF_8);
		assertEquals("B", Rfc2047Encoder.getEncodingForData(data));
	}

	@Test
	public void testGetEncodingForEmpty() {
		assertEquals("B", Rfc2047Encoder.getEncodingForData(new byte[0]));
	}

	// ========== encodeB tests ==========

	@Test
	public void testEncodeBSimple() {
		byte[] data = "Hello".getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeB(data, "UTF-8");
		// Pure ASCII should not be encoded
		assertEquals("Hello", encoded);
	}

	@Test
	public void testEncodeBWithNonASCII() {
		byte[] data = "Caf\u00e9".getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeB(data, "UTF-8");
		// Should contain an encoded word
		assertTrue(encoded.contains("=?UTF-8?B?"));
		assertTrue(encoded.contains("?="));
		// Should be decodable
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals("Caf\u00e9", decoded);
	}

	@Test
	public void testEncodeBJapanese() {
		byte[] data = "\u65e5\u672c\u8a9e".getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeB(data, "UTF-8");
		assertTrue(encoded.contains("=?UTF-8?B?"));
		// Verify round-trip
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals("\u65e5\u672c\u8a9e", decoded);
	}

	@Test
	public void testEncodeBMixed() {
		byte[] data = "Hello \u65e5\u672c\u8a9e World".getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeB(data, "UTF-8");
		// Should contain ASCII parts and encoded parts
		assertTrue(encoded.contains("Hello"));
		assertTrue(encoded.contains("=?UTF-8?B?"));
		// Verify round-trip
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals("Hello \u65e5\u672c\u8a9e World", decoded);
	}

	// ========== encodeQ tests ==========

	@Test
	public void testEncodeQSimple() {
		byte[] data = "Hello".getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeQ(data, "UTF-8");
		// Pure ASCII should not be encoded
		assertEquals("Hello", encoded);
	}

	@Test
	public void testEncodeQWithNonASCII() {
		byte[] data = "Caf\u00e9".getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeQ(data, "UTF-8");
		assertTrue(encoded.contains("=?UTF-8?Q?"));
		// Verify round-trip
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals("Caf\u00e9", decoded);
	}

	@Test
	public void testEncodeQHighBytes() {
		// Test that high bytes are properly hex-encoded
		byte[] data = new byte[] { (byte) 0xC3, (byte) 0xA9 }; // UTF-8 for 'U+00E9'
		String encoded = Rfc2047Encoder.encodeQ(data, "UTF-8");
		assertTrue(encoded.contains("=C3"));
		assertTrue(encoded.contains("=A9"));
	}

	// ========== encodeHeaderValue tests ==========

	@Test
	public void testEncodeHeaderValueASCII() {
		byte[] data = "Hello World".getBytes(StandardCharsets.US_ASCII);
		String encoded = Rfc2047Encoder.encodeHeaderValue(data, StandardCharsets.UTF_8);
		assertEquals("Hello World", encoded);
	}

	@Test
	public void testEncodeHeaderValueNonASCII() {
		byte[] data = "Caf\u00e9".getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeHeaderValue(data, StandardCharsets.UTF_8);
		// Should be encoded
		assertTrue(encoded.contains("=?UTF-8?"));
		// Verify round-trip
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals("Caf\u00e9", decoded);
	}

	// ========== Round-trip tests ==========

	@Test
	public void testRoundTripSimple() {
		String original = "Hello World";
		byte[] data = original.getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeHeaderValue(data, StandardCharsets.UTF_8);
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals(original, decoded);
	}

	@Test
	public void testRoundTripFrench() {
		String original = "Caf\u00e9 r\u00e9sum\u00e9 na\u00efve";
		byte[] data = original.getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeHeaderValue(data, StandardCharsets.UTF_8);
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals(original, decoded);
	}

	@Test
	public void testRoundTripGerman() {
		String original = "Gr\u00f6\u00dfe \u00dcbung";
		byte[] data = original.getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeHeaderValue(data, StandardCharsets.UTF_8);
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals(original, decoded);
	}

	@Test
	public void testRoundTripJapanese() {
		String original = "\u65e5\u672c\u8a9e\u30c6\u30b9\u30c8";
		byte[] data = original.getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeHeaderValue(data, StandardCharsets.UTF_8);
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals(original, decoded);
	}

	@Test
	public void testRoundTripChinese() {
		String original = "\u4e2d\u6587\u6d4b\u8bd5";
		byte[] data = original.getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeHeaderValue(data, StandardCharsets.UTF_8);
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals(original, decoded);
	}

	@Test
	public void testRoundTripKorean() {
		String original = "\ud55c\uad6d\uc5b4 \ud14c\uc2a4\ud2b8";
		byte[] data = original.getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeHeaderValue(data, StandardCharsets.UTF_8);
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals(original, decoded);
	}

	@Test
	public void testRoundTripRussian() {
		String original = "\u0420\u0443\u0441\u0441\u043a\u0438\u0439 \u0442\u0435\u043a\u0441\u0442";
		byte[] data = original.getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeHeaderValue(data, StandardCharsets.UTF_8);
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals(original, decoded);
	}

	@Test
	public void testRoundTripArabic() {
		String original = "\u0646\u0635 \u0639\u0631\u0628\u064a";
		byte[] data = original.getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeHeaderValue(data, StandardCharsets.UTF_8);
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals(original, decoded);
	}

	@Test
	public void testRoundTripEmoji() {
		String original = "Hello \ud83d\udc4b World \ud83c\udf0d";
		byte[] data = original.getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeHeaderValue(data, StandardCharsets.UTF_8);
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals(original, decoded);
	}

	@Test
	public void testRoundTripLongMixed() {
		String original = "Subject: Re: Fwd: \u65e5\u672c\u8a9e meeting about Gr\u00f6\u00dfe and caf\u00e9 r\u00e9sum\u00e9 \u4f1a\u8bae";
		byte[] data = original.getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeHeaderValue(data, StandardCharsets.UTF_8);
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals(original, decoded);
	}

	// ========== RFC 2047 section 2 - encoded-word length limit tests ==========

	@Test
	public void testMaxEncodedWordLengthConstant() {
		assertEquals(75, Rfc2047Encoder.MAX_ENCODED_WORD_LENGTH);
	}

	@Test
	public void testEncodeBRespects75CharLimit() {
		// Long non-ASCII string that would exceed 75 chars in a single encoded-word
		String original = "\u65e5\u672c\u8a9e\u30c6\u30b9\u30c8\u65e5\u672c\u8a9e\u30c6\u30b9\u30c8\u65e5\u672c\u8a9e\u30c6\u30b9\u30c8\u65e5\u672c\u8a9e\u30c6\u30b9\u30c8";
		byte[] data = original.getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeB(data, "UTF-8");

		// Each encoded-word must be <= 75 chars
		int idx = 0;
		while (idx < encoded.length()) {
			int start = encoded.indexOf("=?", idx);
			if (start < 0) break;
			int end = encoded.indexOf("?=", start + 2);
			assertNotNull("Unclosed encoded-word at " + start, end >= 0 ? "" : null);
			int wordLen = end + 2 - start;
			assertTrue("Encoded-word length " + wordLen + " exceeds 75: " +
					encoded.substring(start, end + 2), wordLen <= 75);
			idx = end + 2;
		}

		// Verify round-trip
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals(original, decoded);
	}

	@Test
	public void testEncodeQRespects75CharLimit() {
		// Long non-ASCII string
		byte[] data = new byte[50];
		for (int i = 0; i < data.length; i++) {
			data[i] = (byte) (0x80 + (i % 0x40)); // high bytes
		}
		String encoded = Rfc2047Encoder.encodeQ(data, "UTF-8");

		// Each encoded-word must be <= 75 chars
		int idx = 0;
		while (idx < encoded.length()) {
			int start = encoded.indexOf("=?", idx);
			if (start < 0) break;
			int end = encoded.indexOf("?=", start + 2);
			assertNotNull("Unclosed encoded-word at " + start, end >= 0 ? "" : null);
			int wordLen = end + 2 - start;
			assertTrue("Encoded-word length " + wordLen + " exceeds 75: " +
					encoded.substring(start, end + 2), wordLen <= 75);
			idx = end + 2;
		}
	}

	@Test
	public void testEncodeBShortStringDoesNotSplit() {
		// Short non-ASCII string should fit in a single encoded-word
		byte[] data = "Caf\u00e9".getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeB(data, "UTF-8");

		// Count encoded-word openers: "=?charset?B?" pattern
		java.util.regex.Matcher m = java.util.regex.Pattern
				.compile("=\\?[^?]+\\?[BbQq]\\?").matcher(encoded);
		int count = 0;
		while (m.find()) {
			count++;
		}
		assertEquals("Short string should produce exactly one encoded-word", 1, count);
	}

	@Test
	public void testEncodeBLongJapaneseRoundTrip() {
		// A very long Japanese string that will require multiple encoded-words
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < 100; i++) {
			sb.append("\u3042");
		}
		String original = sb.toString();
		byte[] data = original.getBytes(StandardCharsets.UTF_8);
		String encoded = Rfc2047Encoder.encodeB(data, "UTF-8");

		// Verify all encoded-words are within limit
		int idx = 0;
		while (idx < encoded.length()) {
			int start = encoded.indexOf("=?", idx);
			if (start < 0) break;
			int end = encoded.indexOf("?=", start + 2);
			int wordLen = end + 2 - start;
			assertTrue("Encoded-word length " + wordLen + " exceeds 75",
					wordLen <= 75);
			idx = end + 2;
		}

		// Verify round-trip
		String decoded = Rfc2047Decoder.decodeEncodedWords(encoded);
		assertEquals(original, decoded);
	}
}

