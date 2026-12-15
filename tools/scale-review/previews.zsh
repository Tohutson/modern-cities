#!/bin/zsh
# Usage: zsh tools/scale-review/previews.zsh base 192,448 3G [seed ...]
set -u
root=${0:A:h:h:h}
java=${JAVA_HOME:-$(/usr/libexec/java_home -v 25)}/bin/java
group=$1
radii=$2
heap=$3
shift 3
seeds=(12345 2026 42 314159265 -2718281828)
if (( $# )); then seeds=("$@"); fi
for seed in "${seeds[@]}"; do
  run=task8-${seed}-${group}
  dir=$root/evidence/city-preview/$run
  mkdir -p "$dir:h"
  mkdir "$dir" || continue
  print 'eula=true' > "$dir/eula.txt"
  cat > "$dir/server.properties" <<PROPERTIES
level-seed=$seed
server-ip=127.0.0.1
server-port=0
view-distance=3
simulation-distance=3
max-tick-time=-1
PROPERTIES
  (
    cd "$dir" || exit
    "$java" "-Xmx$heap" -XX:ActiveProcessorCount=6 \
      "-Dfabric.dli.config=$root/.gradle/loom-cache/launch.cfg" \
      -Dfabric.dli.env=server -Dfabric.dli.main=net.fabricmc.loader.impl.launch.knot.KnotServer \
      -Djava.awt.headless=true "-Dmoderncities.preview.radii=$radii" \
      "@$root/evidence/task8/CityPreview.args" net.fabricmc.devlaunchinjector.Main nogui \
      > "$root/evidence/task8/$run.log" 2>&1
  )
  print "$?" > "$dir/exit-status.txt"
done
