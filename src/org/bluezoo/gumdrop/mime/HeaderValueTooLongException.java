/*
 * HeaderValueTooLongException.java
 * Copyright (C) 2026 Chris Burdess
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

package org.bluezoo.gumdrop.mime;

/**
 * Exception indicating that an unfolded header value exceeded the maximum
 * permitted size. Used to prevent unbounded buffer allocation from folded
 * header lines (RFC 5322 allows folding; receivers may enforce limits).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc5322#section-2.2">RFC 5322 section 2.2</a>
 */
public class HeaderValueTooLongException extends MimeParseException {

	private static final long serialVersionUID = 1L;

	/**
	 * Constructs a new exception with the specified message and locator.
	 *
	 * @param message the detail message
	 * @param locator the locator providing position information
	 */
	public HeaderValueTooLongException(String message, MimeLocator locator) {
		super(message, locator);
	}
}
