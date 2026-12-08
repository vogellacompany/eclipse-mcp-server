package com.vogella.eclipse.mcp.server.internal;

import java.util.Base64;
import java.util.List;

import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceSpecification;
import io.modelcontextprotocol.spec.McpSchema.BlobResourceContents;
import io.modelcontextprotocol.spec.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.spec.McpSchema.Resource;
import io.modelcontextprotocol.spec.McpSchema.ResourceContents;
import io.modelcontextprotocol.spec.McpSchema.TextResourceContents;

/** The skill files as resources of the session-based server, whose revisions have no Skills extension. */
public final class SessionSkillResources {

	private SessionSkillResources() {
	}

	public static List<SyncResourceSpecification> of(SkillCatalog catalog) {
		return catalog.files().stream().map(file -> new SyncResourceSpecification(
				Resource.builder(file.uri(), file.uri().substring(SkillCatalog.SCHEME.length())).mimeType(file.mimeType())
						.size(Long.valueOf(file.content().length)).build(),
				(exchange, request) -> {
					String text = file.text();
					ResourceContents contents = text != null ? new TextResourceContents(file.uri(), file.mimeType(), text)
							: new BlobResourceContents(file.uri(), file.mimeType(),
									Base64.getEncoder().encodeToString(file.content()));
					return new ReadResourceResult(List.of(contents));
				})).toList();
	}
}
