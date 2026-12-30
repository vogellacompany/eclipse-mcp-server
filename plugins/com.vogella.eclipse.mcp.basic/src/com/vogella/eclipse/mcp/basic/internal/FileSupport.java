package com.vogella.eclipse.mcp.basic.internal;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.core.resources.IContainer;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.WorkspaceSync;

/**
 * Helpers shared by the tools that read or write a single workspace file.
 */
final class FileSupport {

	private FileSupport() {
	}

	/**
	 * Refreshes the file, or its nearest existing ancestor when it is not in the resource tree yet, and answers why it
	 * could not within the call's time, or {@code null}.
	 */
	static String refresh(IFile file, IProgressMonitor monitor) throws CoreException {
		IResource target = file;
		while (target != null && !target.exists()) {
			target = target.getParent();
		}
		return WorkspaceSync.refreshWithinBudget(target, monitor);
	}

	/** The folders between the project and the file that do not exist yet, outermost first. */
	static List<IFolder> missingParents(IFile file) {
		List<IFolder> missing = new ArrayList<>();
		IContainer parent = file.getParent();
		while (parent instanceof IFolder folder && !folder.exists()) {
			missing.add(0, folder);
			parent = folder.getParent();
		}
		return missing;
	}

	static boolean isBinary(byte[] bytes) {
		for (int i = 0; i < Math.min(bytes.length, 8000); i++) {
			if (bytes[i] == 0) {
				return true;
			}
		}
		return false;
	}

	/** The text in the charset, or an error where a plain conversion would write question marks for what it lacks. */
	static byte[] encode(String text, Charset charset) throws CharacterCodingException {
		ByteBuffer encoded = charset.newEncoder().encode(CharBuffer.wrap(text));
		byte[] bytes = new byte[encoded.remaining()];
		encoded.get(bytes);
		return bytes;
	}

	static String notEncodable(String path, Charset charset) {
		return "The text has characters that %s, the encoding of '%s', cannot hold, so nothing was written. Write them as escapes, or write the file with charset UTF-8."
				.formatted(charset.name(), path);
	}

	/** The charset Eclipse has for the file, falling back to UTF-8 when it is unknown. */
	static String charset(IFile file) {
		try {
			String name = file.getCharset();
			return Charset.isSupported(name) ? name : "UTF-8";
		} catch (CoreException | IllegalArgumentException e) {
			return "UTF-8";
		}
	}
}
