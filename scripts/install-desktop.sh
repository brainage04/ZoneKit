#!/usr/bin/env bash
#   scripts/install-desktop.sh [APP_DIR]     APP_DIR defaults to the :focusblock-desktop:createDistributable output
#   scripts/install-desktop.sh --uninstall
#
# Needs rsync. On NixOS the app also needs libGL, libX11, libfontconfig and libstdc++, which Skiko loads at start. The launcher puts
# them first on LD_LIBRARY_PATH from the pinned nixpkgs of /etc/nixos, plus /run/opengl-driver/lib for the GPU driver.
# Every /nix/store path the app or the launcher uses gets a GC root under focusblock/gcroots, so nix-collect-garbage keeps them.
set -euo pipefail

name=FocusBlock
title=FocusBlock
id=focusblock
categories='Utility;'
comment='Focus block status and lunch break'
# AWT derives WM_CLASS from the main class: io.github.brainage04.focusblock.MainKt, with dots as dashes.
wm_class=io-github-brainage04-focusblock-MainKt
lib_attrs=(libglvnd libx11 fontconfig.lib stdenv.cc.cc.lib)

repo=$(cd "$(dirname "$0")/.." && pwd)
data=${XDG_DATA_HOME:-$HOME/.local/share}
dest=$data/$id
launcher=$HOME/.local/bin/$id
entry=$data/applications/$id.desktop
icon=$data/icons/hicolor/scalable/apps/$id.svg

if [[ ${1:-} == --uninstall ]]; then
  # The server address and token are in the same folder and stay.
  rm -rf -- "$dest/app" "$dest/gcroots" "$launcher" "$entry" "$icon"
  echo "Removed $name. Its server address and token stay in $dest"
  exit 0
fi

app=${1:-$repo/focusblock-desktop/build/compose/binaries/main/app/$name}
[[ -x $app/bin/$name ]] || { echo "install-desktop: $app/bin/$name is not built. Run :focusblock-desktop:createDistributable first." >&2; exit 1; }

mkdir -p "$dest" "$(dirname "$launcher")" "$(dirname "$entry")" "$(dirname "$icon")"
library_line=
if [[ -e /etc/NIXOS ]]; then
  # GC roots: one per library attribute, and one per store path found inside the app (the jlink runtime's rpaths).
  # The new roots join the old ones, which go only after the new app is in place.
  roots=$dest/gcroots/$(date +%s%N)
  mkdir -p "$roots/libs" "$roots/refs"
  lib_path=
  for attr in "${lib_attrs[@]}"; do
    attr_path=$(nix eval --raw --inputs-from /etc/nixos "nixpkgs#$attr.outPath")
    nix-store --add-root "$roots/libs/$attr" --indirect --realise "$attr_path" >/dev/null
    lib_path+=$attr_path/lib:
  done
  while read -r store_path; do
    [[ -e $store_path ]] || { echo "install-desktop: the app needs $store_path, which this host does not have" >&2; exit 1; }
    nix-store --add-root "$roots/refs/$(basename "$store_path")" --indirect --realise "$store_path" >/dev/null
  done < <(grep -rhaoE '/nix/store/[0-9a-z]{32}-[A-Za-z0-9+._-]+' "$app" | sort -u)
  library_line="export LD_LIBRARY_PATH=\"${lib_path}/run/opengl-driver/lib\${LD_LIBRARY_PATH:+:\$LD_LIBRARY_PATH}\""
fi
rsync -a --delete "$app/" "$dest/app/"

cat >"$launcher" <<EOF
#!/usr/bin/env bash
$library_line
exec "$dest/app/bin/$name" "\$@"
EOF
chmod +x "$launcher"
[[ -z $library_line ]] || find "$dest/gcroots" -mindepth 1 -maxdepth 1 ! -path "$roots" -exec rm -r -- {} +

cp "$repo/focusblock-desktop/packaging/$id.svg" "$icon"
cat >"$entry" <<EOF
[Desktop Entry]
Type=Application
Name=$title
Comment=$comment
Exec="$launcher"
Icon=$id
Terminal=false
Categories=$categories
StartupWMClass=$wm_class
EOF
echo "Installed $name: $entry"
