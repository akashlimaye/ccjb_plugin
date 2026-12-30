<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# Claude-code-ui Changelog

## [Unreleased]

### Added

- **Claude Code** tool window, powered by the Claude models in GitHub Copilot, with streaming chat and a model switcher.
- Reuses your existing GitHub Copilot sign-in, with a GitHub device sign-in fallback.
- Agent tools for reading, searching and editing files and running commands, with approval prompts and inline diffs.
- Context chip that attaches the active file or selection.
- Security hardening:
  - Symlink-safe project sandbox.
  - No remote content loaded while rendering chat.
  - Redirects disabled for authenticated requests.
  - Enterprise tokens are never sent to github.com.
- Robustness:
  - Tool output is capped and file reads are paged.
  - History is compacted to fit the context window, with one retry when Copilot reports an overflow.
  - Stalled streams time out.
  - Truncated tool calls are never executed.
  - Commands that ignore SIGINT are force-killed.
