package com.vogella.eclipse.mcp.server.internal;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.BlobResourceContents;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.modern.McpSchema.Resource;
import io.modelcontextprotocol.modern.McpSchema.ResourceContents;
import io.modelcontextprotocol.modern.McpSchema.Result;
import io.modelcontextprotocol.modern.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.modern.McpSchema.TextResourceContents;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.McpFeature;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncResource;
import io.modelcontextprotocol.modern.server.feature.McpSyncResourceRepository;
import io.modelcontextprotocol.modern.server.feature.ResourcesPage;
import reactor.core.publisher.Mono;

/**
 * The Skills extension (io.modelcontextprotocol/skills): {@code skills/list} and
 * {@code skills/get} over a {@link SkillCatalog}, whose files {@link #resources} serves
 * through {@code resources/read}.
 */
public final class SkillsFeature implements McpFeature {

	public static final String EXTENSION = "io.modelcontextprotocol/skills"; //$NON-NLS-1$

	static final String LIST = "skills/list"; //$NON-NLS-1$

	static final String GET = "skills/get"; //$NON-NLS-1$

	/** Skills change only when the server restarts, which a client cannot see, so a short time keeps it current. */
	private static final long TTL_MILLIS = 60_000;

	private final SkillCatalog catalog;

	public SkillsFeature(SkillCatalog catalog) {
		this.catalog = catalog;
	}

	@Override
	public Set<String> methods() {
		return Set.of(LIST, GET);
	}

	@Override
	public void capabilities(ServerCapabilities.Builder builder) {
		builder.extension(EXTENSION, Map.of());
	}

	@Override
	public Mono<? extends McpAsyncResponse<? extends Result>> handle(McpRequestContext ctx, Object params) {
		return Mono.fromSupplier(() -> {
			if (LIST.equals(ctx.method())) {
				return McpAsyncResponse.result(
						new ExtensionResults.SkillsList(catalog.skills().stream().map(SkillCatalog.Skill::entry).toList(),
								TTL_MILLIS));
			}
			String uri = params instanceof Map<?, ?> map && map.get("uri") instanceof String text ? text : null; //$NON-NLS-1$
			if (uri == null) {
				throw McpException.invalidParams("skills/get needs the uri of a skill's SKILL.md"); //$NON-NLS-1$
			}
			SkillCatalog.Skill skill = catalog.skill(uri);
			if (skill == null) {
				throw McpException.invalidParams("Unknown skill: " + uri); //$NON-NLS-1$
			}
			return McpAsyncResponse.result(new ExtensionResults.SkillGet(skill.entry(), TTL_MILLIS));
		});
	}

	/** The skill files as resources, listed and read like any other. */
	public McpSyncResourceRepository resources() {
		List<Resource> listed = catalog.files().stream()
				.map(file -> Resource.builder(file.uri(), file.uri().substring(SkillCatalog.SCHEME.length()))
						.mimeType(file.mimeType()).size(Long.valueOf(file.content().length)).build())
				.toList();
		return new McpSyncResourceRepository() {
			@Override
			public ResourcesPage list(McpRequestContext ctx, String cursor) {
				return ResourcesPage.of(listed);
			}

			@Override
			public McpSyncResource find(McpRequestContext ctx, String uri) {
				SkillCatalog.SkillFile file = catalog.file(uri);
				if (file == null) {
					return null;
				}
				return McpSyncResource.of((context, request) -> {
					String text = file.text();
					ResourceContents contents = text != null
							? new TextResourceContents(file.uri(), file.mimeType(), text, null)
							: new BlobResourceContents(file.uri(), file.mimeType(),
									Base64.getEncoder().encodeToString(file.content()), null);
					return McpSyncResponse.result(ReadResourceResult.builder(List.of(contents)).ttlMs(TTL_MILLIS)
							.cacheScope(CacheScope.PUBLIC).build());
				});
			}
		};
	}
}
