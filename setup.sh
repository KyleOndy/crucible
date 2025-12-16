#!/usr/bin/env bash
# Crucible global setup script

# Detect where to install the wrapper
if [[ ":$PATH:" == *":$HOME/bin:"* ]] && mkdir -p "$HOME/bin" 2>/dev/null; then
	INSTALL_DIR="$HOME/bin"
elif [[ ":$PATH:" == *":$HOME/.local/bin:"* ]] && mkdir -p "$HOME/.local/bin" 2>/dev/null; then
	INSTALL_DIR="$HOME/.local/bin"
else
	echo "Error: No writable directory found in PATH"
	echo "Common locations to add to PATH:"
	echo "  - $HOME/bin"
	echo "  - $HOME/.local/bin"
	echo "Please create one of these directories and add it to your PATH"
	exit 1
fi

# Get the absolute path to crucible directory
CRUCIBLE_DIR="$(cd "$(dirname "$0")" && pwd)"

# Create the wrapper script
cat >"$INSTALL_DIR/c" <<EOF
#!/usr/bin/env bash
# Capture user's current directory before changing
export CRUCIBLE_USER_DIR="\$PWD"
exec bash -c 'cd "\$1" && bb crucible "\${@:2}"' _ "$CRUCIBLE_DIR" "\$@"
EOF

chmod +x "$INSTALL_DIR/c"
echo "✓ Crucible wrapper installed to $INSTALL_DIR/c"
echo "✓ You can now use 'c' from anywhere"

# Install zsh completions
if command -v zsh &>/dev/null; then
	echo ""
	echo "Installing zsh completions..."

	# Use XDG-compliant user completion directory
	ZSH_COMPLETIONS_DIR="$HOME/.local/share/zsh/site-functions"

	if mkdir -p "$ZSH_COMPLETIONS_DIR" 2>/dev/null; then
		# Generate and install completion
		cd "$CRUCIBLE_DIR" && bb crucible completion zsh >"$ZSH_COMPLETIONS_DIR/_crucible"
		echo "✓ Zsh completions installed to $ZSH_COMPLETIONS_DIR/_crucible"

		# Check if fpath includes this directory
		if ! zsh -c "echo \$fpath" 2>/dev/null | grep -q "$ZSH_COMPLETIONS_DIR"; then
			echo ""
			echo "Note: Add this to your ~/.zshrc to enable completions:"
			echo "  fpath=(~/.local/share/zsh/site-functions \$fpath)"
			echo "  autoload -Uz compinit && compinit"
		else
			echo "✓ Completions directory is in fpath"
			echo "  Run 'exec zsh' or restart your shell to enable completions"
		fi
	else
		echo "⚠ Could not create completion directory"
		echo "  To manually install, run:"
		echo "    mkdir -p ~/.local/share/zsh/site-functions"
		echo "    bb crucible completion zsh > ~/.local/share/zsh/site-functions/_crucible"
		echo "  Then add to ~/.zshrc:"
		echo "    fpath=(~/.local/share/zsh/site-functions \$fpath)"
		echo "    autoload -Uz compinit && compinit"
	fi
else
	echo ""
	echo "Note: zsh not found, skipping completion installation"
fi
