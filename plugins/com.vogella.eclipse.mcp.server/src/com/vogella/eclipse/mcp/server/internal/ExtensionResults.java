package com.vogella.eclipse.mcp.server.internal;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.CacheableResult;
import io.modelcontextprotocol.modern.McpSchema.Result;
import io.modelcontextprotocol.modern.McpSchema.ResultType;

/** The results of the methods the Skills and Tasks extensions add, which the SDK does not model. */
final class ExtensionResults {

	/** What {@code tasks/get} answers and, with {@code resultType} "task", what a task-backed {@code tools/call} does. */
	static final String TASK = "task"; //$NON-NLS-1$

	private ExtensionResults() {
	}

	@JsonInclude(JsonInclude.Include.NON_NULL)
	record SkillsList( // @formatter:off
		@JsonProperty("skills") List<Map<String, Object>> skills,
		@JsonProperty("ttlMs") Long ttlMs,
		@JsonProperty("cacheScope") CacheScope cacheScope,
		@JsonProperty("resultType") String resultType,
		@JsonProperty("_meta") Map<String, Object> meta) implements CacheableResult { // @formatter:on

		SkillsList(List<Map<String, Object>> skills, long ttlMs) {
			this(skills, Long.valueOf(ttlMs), CacheScope.PUBLIC, ResultType.COMPLETE, null);
		}
	}

	@JsonInclude(JsonInclude.Include.NON_NULL)
	record SkillGet( // @formatter:off
		@JsonProperty("skill") Map<String, Object> skill,
		@JsonProperty("ttlMs") Long ttlMs,
		@JsonProperty("cacheScope") CacheScope cacheScope,
		@JsonProperty("resultType") String resultType,
		@JsonProperty("_meta") Map<String, Object> meta) implements CacheableResult { // @formatter:on

		SkillGet(Map<String, Object> skill, long ttlMs) {
			this(skill, Long.valueOf(ttlMs), CacheScope.PUBLIC, ResultType.COMPLETE, null);
		}
	}

	/** A task's state, as {@code tasks/get} answers it and a task-backed call returns it. */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	record TaskState( // @formatter:off
		@JsonProperty("resultType") String resultType,
		@JsonProperty("taskId") String taskId,
		@JsonProperty("status") String status,
		@JsonProperty("statusMessage") String statusMessage,
		@JsonProperty("createdAt") String createdAt,
		@JsonProperty("lastUpdatedAt") String lastUpdatedAt,
		@JsonProperty("ttlMs") Long ttlMs,
		@JsonProperty("pollIntervalMs") Long pollIntervalMs,
		@JsonProperty("result") Map<String, Object> result,
		@JsonProperty("error") Map<String, Object> error,
		@JsonProperty("_meta") Map<String, Object> meta) implements Result { // @formatter:on
	}

	/** The empty acknowledgement of {@code tasks/update} and {@code tasks/cancel}. */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	record Acknowledged( // @formatter:off
		@JsonProperty("resultType") String resultType,
		@JsonProperty("_meta") Map<String, Object> meta) implements Result { // @formatter:on

		Acknowledged() {
			this(ResultType.COMPLETE, null);
		}
	}
}
