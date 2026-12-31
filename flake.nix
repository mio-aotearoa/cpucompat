{
  description = "cpucompat: multi-architecture CPU interpreter with pinned RISC-V test sources";

  inputs = {
    nixpkgs.url = "https://nixos.org/channels/nixpkgs-unstable/nixexprs.tar.zst";

    riscv-tests = {
      url = "github:riscv-software-src/riscv-tests/7cd98fb4c6c96ef2b9c98f232a3538d444eb089e";
      flake = false;
    };

    riscv-test-env = {
      url = "github:riscv/riscv-test-env/a1c373ec89a3500630bafabf406108a8fc568bcc";
      flake = false;
    };
  };

  outputs =
    {
      self,
      nixpkgs,
      riscv-tests,
      riscv-test-env,
    }:
    let
      systems = [
        "x86_64-linux"
        "aarch64-linux"
        "x86_64-darwin"
        "aarch64-darwin"
      ];
      forAllSystems = f: nixpkgs.lib.genAttrs systems (system: f (import nixpkgs { inherit system; }));
    in
    {
      packages = forAllSystems (pkgs: {
        riscvTestsSrc = pkgs.runCommand "riscv-tests-src" { } ''
          mkdir -p $out
          cp -a ${riscv-tests}/. $out/
        '';

        riscvTestEnvSrc = pkgs.runCommand "riscv-test-env-src" { } ''
          mkdir -p $out
          cp -a ${riscv-test-env}/. $out/
        '';
      });
    };
}
