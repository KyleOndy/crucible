{
  description = "Crucible - Clojure development environment with MCP integration";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/ae1aa6751ce85669124f7ad4fd5fd67cb91b52e4";
    mcp-servers-nix = {
      url = "github:natsukium/mcp-servers-nix";
      inputs.nixpkgs.follows = "nixpkgs";
    };
    flake-utils.url = "github:numtide/flake-utils";
  };

  outputs =
    {
      self,
      nixpkgs,
      mcp-servers-nix,
      flake-utils,
    }:
    flake-utils.lib.eachDefaultSystem (
      system:
      let
        pkgs = nixpkgs.legacyPackages.${system};
      in
      {
        devShells.default = pkgs.mkShell {
          buildInputs = with pkgs; [
            # Clojure development
            babashka
            clojure
            openjdk21

            # Linting tools
            clj-kondo # Clojure/ClojureScript/EDN linter
            jq # JSON processor/validator
            nixfmt-tree # Nix formatter
            zprint # Clojure formatter

            # Development tools
            curl
            git
            which

            # Optional: direnv for automatic environment loading
            direnv
          ];

          CLAUDE_CLOJURE_FORMATTER = "zprint";

          shellHook = ''
            # Auto-start Clojure nREPL for MCP integration
            if [ -f .nrepl-port ]; then
              _port=$(cat .nrepl-port)
              if nc -z localhost "$_port" 2>/dev/null; then
                echo "direnv: Clojure nREPL already running on port $_port"
              else
                echo "direnv: Stale .nrepl-port detected, cleaning up..."
                rm -f .nrepl-port
              fi
            fi

            if [ ! -f .nrepl-port ]; then
              echo "direnv: Starting Clojure nREPL server for MCP..."
              mkdir -p logs
              nohup clojure -M:nrepl > logs/clj-nrepl.log 2>&1 < /dev/null &
              disown
            fi
          '';
        };
      }
    );
}
