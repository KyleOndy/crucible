# Future Development Ideas

A list of ideas for future dev work

## Daily Changes Summary

**Implementation thoughts:**

- Add filtering capabilities for daily log entries
- Implement reservoir sampling to get truly random selection
- Add as a section in daily log: "Items for Review"
- Could weight selection by age (older items more likely to be selected)
- Configuration: number of items to select, exclusion filters

## AI Content Iteration

Add the ability to iterate on AI-generated content instead of it being a one-shot generation.

**Implementation thoughts:**

- Save the last generated content to a temp file or workspace
- Add `--iterate` or `-i` flag to load and refine the last generation
- Could support multiple rounds: generate → review → refine → review → finalize
- Add commands like `--show-last` to see the previous generation
- Consider versioning iterations for comparison
- Could integrate with editors for manual refinements between AI passes

## Template Library

Build a library of reusable templates for common types of work (bug reports, feature requests, investigations, incidents).

**Implementation thoughts:**

- Store templates in `workspace/templates/`
- Support variables/placeholders that get filled in during creation
- Command like `c new-entry --template=incident`
- Templates could include standard fields, structure, acceptance criteria patterns
- Could learn from existing entries to suggest new templates

## Work Session Analytics

Track time spent on tasks and provide analytics about work patterns.

**Implementation thoughts:**

- Already tracking work sessions in daily logs
- Parse logs to extract session durations
- Generate weekly/monthly summaries
- Show patterns: most productive times, average session length, task completion rate
- Could integrate with external time tracking tools

## Smart Command Suggestions

When piping output to the log, detect patterns and suggest relevant follow-up commands.

**Implementation thoughts:**

- Detect error messages and suggest debugging commands
- Recognize identifiers and offer to open them or start work
- Pattern match on common outputs (test failures, build errors)
- Non-intrusive: just print suggestions, don't auto-execute
- Could learn from user's command history

## Documentation Generation

Add AI-assisted documentation creation capability.

**Implementation thoughts:**

- `c docs` command for creating documentation
- AI-assisted content generation based on prompts
- Support different doc types: runbooks, post-mortems, design docs
- Use markdown format for consistent formatting
- Could integrate with documentation platforms

## Multi-Task Operations

Perform bulk operations on multiple tasks at once.

**Implementation thoughts:**

- Select tasks by criteria or from a list
- Operations: bulk assign, bulk label, bulk update, bulk comment
- Preview changes before applying
- Useful for planning and cleanup tasks
- Could integrate with review features for bulk grooming

## Integration with Git

Link git commits and branches to tasks automatically.

**Implementation thoughts:**

- Parse task ID from branch names
- Auto-add task ID to commit messages if not present
- Command to create branch from current task: `c branch`
- Show git status in daily log for tasks being worked on
- Could add commit messages to task tracking

## Local Task Cache

Cache frequently accessed task data locally for offline access and faster operations.

**Implementation thoughts:**

- SQLite database in workspace for task metadata
- Sync on demand or periodically
- Enable offline task viewing and searching
- Faster autocomplete for task IDs
- Could store custom metadata locally

## AI Code Review Integration

When working on a task, get AI assistance for code review before pushing.

**Implementation thoughts:**

- `c review` command that uses git diff
- Context-aware based on task type (bug fix vs feature)
- Checks for common issues based on task description
- Could integrate with the content generation AI for consistency
- Generate review comments in task notes

## Git commit message builder / helper

A command that helps generate a git commit message with context and proper spelling and grammar.

- Respects the `.github/pull_request_template.md` for formatting.
- Uses git diff context to write meaningful messages
- Supports conventional commit format
