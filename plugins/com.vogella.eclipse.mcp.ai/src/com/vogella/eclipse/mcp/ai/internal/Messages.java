package com.vogella.eclipse.mcp.ai.internal;

/**
 * The texts of the AI perspective.
 */
final class Messages {

	static final String welcomeHeader = "Claude Code";
	static final String welcomeTitle = "Claude Code sessions";
	static final String welcomeHint = "Start a session in a project, or pick a running one from the panel. Sessions started here keep running while you look at another one.";
	static final String readOnlySuffix = "  (read-only transcript)";
	static final String toggleSessions = "Sessions";
	static final String searchSessions = "Search sessions";
	static final String projectsSection = "Projects";
	static final String readingTranscript = "Reading Claude Code transcript";
	static final String transcriptEmpty = "The transcript has no messages yet.";
	static final String speakerUser = "You";
	static final String speakerClaude = "Claude";
	static final String newSession = "New Session";
	static final String newSessionTooltip = "Start Claude Code in a project or folder";
	static final String chooseFolder = "Choose Folder...";
	static final String chooseFolderMessage = "Folder to start Claude Code in";
	static final String attach = "Attach to tmux Pane";
	static final String showTranscript = "Show Transcript";
	static final String closeTerminal = "Close Terminal";
	static final String claudeNotFound = "Claude Code was not found on the PATH, in ~/.local/bin or in ~/.claude/local.";
	static final String tmuxPaneGone = "tmux no longer knows the pane this session ran in.";
	static final String statusStarting = "starting";
	static final String statusEnded = "ended";
	static final String notificationTitle = "Claude is waiting";
	static final String notificationShow = "<a>Show terminal</a>";
	static final String externalTooltip = "Started outside Eclipse: its screen lives in another terminal, so this shows its transcript.";

	private Messages() {
	}

	static String transcriptMissing(ClaudeSession session) {
		return "No transcript yet for session " + session.sessionId()
				+ ". Claude Code writes it with the first prompt.";
	}

	static String olderMessagesOmitted(int count) {
		return "(" + count + " older messages not shown)";
	}

	static String notificationText(String name, String folder) {
		return name + " in " + folder + " finished and waits for you.";
	}

	static String attachTitle(String target) {
		return "tmux " + target;
	}
}
