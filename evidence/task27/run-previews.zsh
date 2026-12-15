#!/bin/zsh
set -u
cd "${0:A:h}/../.."
mkdir -p evidence/task27/work
failed=0
for pass in first second
do
  for site in 4396-640 4396-1000 4396-2000 wet-2000
  do
    args=()
    radius=${site##*-}
    case $site in
      4396-640) args+=(-PframeSite=evidence/city-world/task26b-final-4396-640-forward/seeded-inputs.json) ;;
      4396-2000) args+=(-PframeSite=evidence/city-world/task26b-indexed-4396-2000-forward/seeded-inputs.json -PframeSurvey=evidence/task23/work/sparse-selected/coarse.json) ;;
      wet-2000) args+=(-PframeSite=evidence/task11/baseline/site.json -PframeWaterworks=evidence/task23/work/wet-3/works.json -PframeSurvey=evidence/task23/work/wet-3/coarse.json) ;;
    esac
    output=evidence/task27/work/$pass-$site
    if ! ./gradlew --offline exportFramedHistory -PframeRadius=$radius -PframeOutput=$output "${args[@]}" > $output.log 2>&1; then
      failed=1
    fi
    tail -8 "$output.log"
  done
done
exit $failed
