{
  description = "Bajtek dev shell";

  inputs.nixpkgs.url = "github:nixos/nixpkgs/nixos-unstable";

  outputs =
    { nixpkgs, ... }:
    let
      forAllSystems =
        f: nixpkgs.lib.genAttrs [ "x86_64-linux" "aarch64-linux" ] (s: f nixpkgs.legacyPackages.${s});
    in
    {
      devShells = forAllSystems (
        pkgs:
        let
          jdk = pkgs.jdk25;
        in
        {
          # clangStdenv makes `cc`/`c++` clang, which matches what clangd understands.
          default = pkgs.mkShell.override { stdenv = pkgs.clangStdenv; } {
            packages = [
              jdk
              (pkgs.maven.override { jdk_headless = jdk; })
              (pkgs.gradle_9.override { java = jdk; })
              pkgs.jdt-language-server
              pkgs.google-java-format
              pkgs.just
              pkgs.doctest
              # clangd, clang-format and clang-tidy, wrapped to find the Nix headers.
              pkgs.clang-tools
            ];

            JAVA_HOME = jdk.home;
          };
        }
      );
    };
}
