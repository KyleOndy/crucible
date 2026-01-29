# Crucible Setup Guide

This guide walks you through setting up Crucible for daily productivity workflows.

## Available Commands

Crucible provides these core commands:

- `help` - Show command help
- `l` - Open today's daily log in your editor (shortcut)
- `log daily` - Open today's daily log in your editor
- `pipe [command]` - Pipe stdin to daily log (optionally log the command)

## Quick Start

### 1. Install Global Command

Run the setup script to install the `c` command globally:

```bash
./setup.sh
```

This creates a global `c` wrapper that works from anywhere on your system. No shell aliases needed.

#### Enhanced Command Logging with cpipe

The `cpipe` function provides automatic command logging for Crucible's pipe functionality. Instead of manually typing commands like `kubectl get pods | c pipe "kubectl get pods"`, you can simply use `cpipe "kubectl get pods"`.

##### Bash Users

Add this to your `~/.bashrc` or `~/.bash_profile`:

```bash
# Crucible cpipe function for automatic command logging
cpipe() {
    eval "$*" | c pipe "$*"
}
```

##### Zsh Users

Add this to your `~/.zshrc`:

```zsh
# Crucible cpipe function for automatic command logging
cpipe() {
    eval "$*" | c pipe "$*"
}
```

##### Fish Users

Create the file `~/.config/fish/functions/cpipe.fish`:

```fish
function cpipe
    eval $argv | c pipe "$argv"
end
```

##### Activation

After adding the function to your shell profile:

```bash
# Reload your profile
source ~/.bashrc    # For bash
source ~/.zshrc     # For zsh
# Fish functions are loaded automatically
```

Or simply restart your terminal.

##### Usage Examples

**Basic Commands:**

```bash
cpipe "ls -la"
cpipe "ps aux | grep docker"
cpipe "kubectl get pods"
```

**Tee-like Behavior (Enhanced!):**
Crucible's pipe functionality acts like an enhanced `tee` - it logs the output AND passes it through to the next command:

```bash
# Log kubectl output and continue processing
kubectl get pods | c pipe "kubectl get pods" | grep Running | wc -l

# Log file contents and sort them
cat users.txt | c pipe "cat users.txt" | sort | uniq

# Debug pipeline by logging intermediate results
ps aux | c pipe "ps aux" | grep python | c pipe "grep python" | awk '{print $2}'
```

**Complex Pipelines:**

```bash
cpipe "kubectl get pods | grep Running | awk '{print \$1}'"
cpipe "cat /var/log/syslog | grep ERROR | tail -10"
cpipe "docker ps | grep -v CONTAINER"
```

##### Advanced cpipe Options

**Enhanced cpipe with Error Handling:**
For more robust error handling, you can use this enhanced version:

```bash
cpipe() {
    local cmd="$*"
    local exit_code

    # Execute the command and capture exit code
    eval "$cmd" | c pipe "$cmd"
    exit_code=${PIPESTATUS[0]}  # bash
    # exit_code=$pipestatus[1]   # zsh (uncomment for zsh)

    # Show exit code if command failed
    if [ $exit_code -ne 0 ]; then
        echo "Command exited with code: $exit_code" | c pipe "Exit code for: $cmd"
    fi

    return $exit_code
}
```

**cpipe with Timestamp in Command Log:**

```bash
cpipe() {
    local cmd="$*"
    local timestamp=$(date '+%H:%M:%S')
    eval "$cmd" | c pipe "[$timestamp] $cmd"
}
```

**cpipe with Working Directory Context:**

```bash
cpipe() {
    local cmd="$*"
    local pwd_short=$(basename "$PWD")
    eval "$cmd" | c pipe "[$pwd_short] $cmd"
}
```


### Core Requirements

1. **Babashka** - Clojure scripting runtime
   - Install from: https://github.com/babashka/babashka#installation
   - Nix: `nix-env -iA nixpkgs.babashka`

2. **Text Editor** - For daily log editing
   - Set in shell config: `export EDITOR=vim` (or `nvim`, `emacs`, etc.)

### Optional but Recommended

1. **cpipe function** - For automatic command logging
   - See setup instructions above

2. **Workspace directory** - Will be created automatically
   - Default location: `./workspace/` in the Crucible directory

## Command Usage

After running `./setup.sh`, you can use `c` commands from anywhere:

### Daily Log Management

```bash
# Open today's daily log (shortcut)
c l

# Open today's daily log (full command)
c log daily

# Pipe command output to daily log
kubectl get pods | c pipe "kubectl get pods"

# Use cpipe for automatic logging
cpipe "ls -la"
cpipe "docker ps"
```


### Password Manager Integration

Any config value can use the `pass:` prefix to fetch from the pass password manager:

```clojure
```

### Workspace Configuration

Customize where files are stored:

```clojure
{:workspace {:root-dir "~/crucible-workspace"
             :logs-dir "logs"
             :docs-dir "docs"}}
```

### Configuration Loading Order

Configuration is loaded from (later overrides earlier):

1. Built-in defaults
2. `~/.config/crucible/config.edn` (user config)
3. `./crucible.edn` (project-specific config)
4. Environment variables (`CRUCIBLE_*`)
5. Password manager resolution (for `pass:` prefixed values)

## Troubleshooting

### Common Issues

1. **Command not found: bb**
   - Install Babashka: https://github.com/babashka/babashka#installation

   - Check your API token is valid
   - Ensure your username/email is correct

3. **Editor not opening for daily log**
   - Set `$EDITOR` environment variable: `export EDITOR=nano`
   - Add to your shell config file for persistence

4. **Workspace permissions**
   - Crucible will create the workspace directory automatically
   - Check write permissions in the current directory

### Testing Your Setup

```bash
# Test basic functionality
c help

# Test daily log (should open your editor)
c log daily

# Test pipe functionality
echo "test" | c pipe "echo test"

```

## Getting More Help

- Run `c help` to see all available commands
- Configuration examples are in `crucible.edn.example`
