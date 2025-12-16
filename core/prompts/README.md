# Crucible AI Prompts

This directory contains the AI prompts used for ticket creation and refinement in Crucible.

## Prompt Files

### ticket-creation.txt

Used for the **first AI enhancement** when creating a ticket with `bb crucible quick-story` (or `qs`).

**Purpose:**

- Transform raw input into professional Jira ticket format
- Expand terse descriptions into clear, actionable requirements
- Structure and clarify the ticket content

**When it's used:**

- First iteration in `--iterate` mode
- Single-pass enhancement without `--iterate` flag

### ticket-refinement.txt

Used for **subsequent iterations** (2+) when using the `--iterate` flag.

**Purpose:**

- Polish spelling, grammar, and formatting
- Fix obvious errors and typos
- Preserve all user content and changes

**When it's used:**

- Second and later iterations in `--iterate` mode
- After the user has edited the AI-enhanced ticket

## Testing Prompts

### Quick Test Workflow

```bash
# 1. Edit a prompt file
$EDITOR prompts/ticket-creation.txt

# 2. Test with a sample ticket
bb crucible qs --iterate "Fix the login bug on the dashboard"

# 3. See which prompt was used
bb crucible qs --iterate --debug-ai "Test ticket"
```

### Iteration Testing

```bash
# Test creation (iteration 1)
bb crucible qs --iterate "Add export feature"
# → Uses ticket-creation.txt
# → Edit in your editor
# → Press 'r' to resubmit

# Test refinement (iteration 2+)
# → Uses ticket-refinement.txt
# → Preserves your changes while fixing errors
```

## Prompt Writing Guidelines

### Output Format

Both prompts **must** produce exactly two lines:

```
Title: [ticket title]
Description: [ticket description]
```

The parser expects this exact format. Any deviation will cause parsing errors.

### Creation Prompt Best Practices

- **Be explicit about structure**: Tell the AI exactly how to format
- **Expand, don't shrink**: Encourage adding context to terse input
- **Preserve technical details**: Don't let AI oversimplify technical terms
- **Professional tone**: Aim for clear, professional language

### Refinement Prompt Best Practices

- **Emphasize preservation**: Make it clear NOT to restructure
- **List what NOT to do**: Explicitly forbid removing user content
- **Focus on surface issues**: Spelling, grammar, minor formatting only
- **When in doubt, don't change**: Default to leaving text unchanged

## Getting Started

### Initialize Prompt Templates

To customize the AI prompts, first copy the default templates to your workspace:

```bash
bb crucible init-prompt
```

This copies both prompt templates from `core/prompts/` to your workspace `prompts/` directory:

- `ticket-creation.txt` - Used for iteration 1
- `ticket-refinement.txt` - Used for iterations 2+

The prompts are automatically used by the ticket creation system, so you can edit them immediately after initialization.

### Template vs. Active Prompts

**Template Prompts** (`core/prompts/`):

- Default templates shipped with Crucible
- Part of the codebase, not user-editable
- Used as the source for `init-prompt` command

**Active Prompts** (`./prompts/`):

- Your customized working prompts
- Automatically loaded by the AI enhancement system
- Can be modified without affecting the codebase

## Customization

### Using Custom Prompts

You can override the default prompts in `.crucible.edn`:

```edn
{:ai {:prompts {:base-path "prompts"
                :ticket-creation {:override "Your custom creation prompt..."}
                :ticket-refinement {:override "Your custom refinement prompt..."}}}}
```

### Prompt Directory Location

By default, Crucible looks for prompts in `./prompts/`. You can change this:

```edn
{:ai {:prompts {:base-path "path/to/custom/prompts"}}}
```

### Testing Multiple Prompt Versions

Create test directories to compare different approaches:

```
prompts/
├── ticket-creation.txt          # Current version
├── ticket-refinement.txt        # Current version
└── experimental/
    ├── ticket-creation-v2.txt   # Testing new approach
    └── ticket-refinement-v2.txt # Testing new approach
```

Then switch between them in your config:

```edn
{:ai {:prompts {:base-path "prompts/experimental"}}}
```

## Troubleshooting

### Prompt Not Being Used

If your edited prompts aren't taking effect:

1. **Check file location**: Verify files are in `prompts/` directory
2. **Check file names**: Must be exactly `ticket-creation.txt` and `ticket-refinement.txt`
3. **Enable debug mode**: Use `--debug-ai` to see which prompt is loaded
4. **Check config overrides**: Config overrides take precedence over files

### Wrong Prompt Being Used

```bash
# See which prompt is being selected
bb crucible qs --iterate --debug-ai "test"

# Look for output like:
# "Iteration 1: Using ticket-creation prompt from file"
# "Iteration 2: Using ticket-refinement prompt from file"
```

### Output Format Errors

If the AI isn't producing the correct format:

1. **Check OUTPUT FORMAT section**: Make sure it's clear and explicit
2. **Add more examples**: Show the exact format you want
3. **Use RULES section**: List what NOT to include
4. **Test with simple input**: "Add a button" should produce clean output

## Examples

### Good Input → Output Examples

**Input:**

```
Fix login bug
```

**After ticket-creation.txt:**

```
Title: Fix login authentication bug
Description: Users are unable to log in to the system. Investigate and resolve the authentication issue affecting user access.
```

**User edits (adds specifics):**

```
Title: Fix login authentication bug on Safari browser
Description: Users on Safari 17+ are unable to log in due to cookie handling issue. Investigate and resolve the authentication issue.
```

**After ticket-refinement.txt:**

```
Title: Fix login authentication bug on Safari browser
Description: Users on Safari 17+ are unable to log in due to cookie handling issue. Investigate and resolve the authentication issue.
```

*(Note: refinement only fixes errors, preserves user additions)*

## Version History

- **v1.0** (2025-01-20): Initial two-prompt system
  - Separated creation and refinement prompts
  - File-based prompt management for easy iteration

## Future Enhancements

Planned prompt types for future development:

- `sprint-planning.txt` - AI assistance for sprint planning
- `daily-summary.txt` - Generating daily work summaries
- `bug-report-template.txt` - Specialized template for bugs
- `feature-request-template.txt` - Specialized template for features
