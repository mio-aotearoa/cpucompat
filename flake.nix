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

    pi32v2-isa = {
      url = "github:tidelands/pi32v2-isa/afcf24b4e16b646df32c6c36028f14056d91d513";
      flake = false;
    };

    coremark = {
      url = "github:eembc/coremark";
      flake = false;
    };
  };

  outputs =
    {
      self,
      nixpkgs,
      riscv-tests,
      riscv-test-env,
      pi32v2-isa,
      coremark,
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
      packages = forAllSystems (pkgs: rec {
        cpucompat = pkgs.maven.buildMavenPackage rec {
          pname = "cpucompat";
          version = "0.1.0";
          src = ./.;
          mvnHash = "sha256-bIe99K+wnHT8pj06zC3H9r51JeOAi8hTusYKSSpCHTI=";
          graalvm = pkgs.graalvmPackages.graalvm-ce;
          doCheck = false;

          nativeBuildInputs = [ pkgs.makeWrapper ];

          installPhase = ''
            runHook preInstall
            mkdir -p $out/bin $out/share/java
            install -Dm644 target/${pname}-${version}.jar $out/share/java/cpucompat.jar
            makeWrapper ${graalvm}/bin/java $out/bin/cpucompat \
              --add-flags "-jar $out/share/java/cpucompat.jar"
            for arch in x86_64 i386 aarch64 arm riscv64 riscv128 riscv32 ppc ppc64 ppc64le xtensa pi32v2 x86_16 rdna4 fds; do
              makeWrapper ${graalvm}/bin/java $out/bin/cpucompat-qemu-$arch \
                --add-flags "-jar $out/share/java/cpucompat.jar"
            done
            runHook postInstall
          '';

          meta = {
            description = "User-mode multi-architecture CPU interpreter on GraalVM Truffle";
            license = pkgs.lib.licenses.mpl20;
            mainProgram = "cpucompat";
          };
        };

        default = cpucompat;

        riscvTestsSrc = pkgs.runCommand "riscv-tests-src" { } ''
          mkdir -p $out
          cp -a ${riscv-tests}/. $out/
        '';

        riscvTestEnvSrc = pkgs.runCommand "riscv-test-env-src" { } ''
          mkdir -p $out
          cp -a ${riscv-test-env}/. $out/
        '';

        pi32v2IsaSrc = pkgs.runCommand "pi32v2-isa-src" { } ''
          mkdir -p $out
          cp -a ${pi32v2-isa}/. $out/
        '';

        coremarkSrc = pkgs.runCommand "coremark-src" { } ''
          mkdir -p $out
          cp -a ${coremark}/. $out/
        '';
      });

      # Tools for scripts/build-linux-boot-fixture.sh. The unwrapped clang can target RISC-V.
      devShells = nixpkgs.lib.genAttrs (builtins.filter (nixpkgs.lib.hasSuffix "-linux") systems) (
        system:
        let
          pkgs = import nixpkgs { inherit system; };
        in
        {
          linuxBoot = pkgs.mkShell {
            packages = [
              pkgs.llvmPackages.clang-unwrapped
              pkgs.llvmPackages.lld
              pkgs.llvmPackages.llvm
              pkgs.flex
              pkgs.bison
              pkgs.bc
              pkgs.perl
              pkgs.curl
              pkgs.xz
            ];
          };
        }
      );

      apps = nixpkgs.lib.genAttrs systems (system: {
        default = {
          type = "app";
          program = "${self.packages.${system}.cpucompat}/bin/cpucompat";
        };
      });
    };
}
