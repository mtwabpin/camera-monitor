{
  description = "Camera Monitor: build shell (JDK, ffmpeg). The Android SDK comes from $ANDROID_HOME.";
  inputs.nixpkgs.url = "github:NixOS/nixpkgs/a70507a5bf7d2cf17e49402ec3da4471a4d2867d";
  outputs = { self, nixpkgs }:
    let
      system = "x86_64-linux";
      pkgs = nixpkgs.legacyPackages.${system};
    in {
      devShells.${system}.default = pkgs.mkShell {
        packages = [ pkgs.jdk21_headless pkgs.ffmpeg-headless pkgs.unzip pkgs.xxd ];
        JAVA_HOME = "${pkgs.jdk21_headless.home}";
      };
    };
}
