#!/bin/bash
# Runs inside F-Droid's own container (registry.gitlab.com/fdroid/fdroidserver:buildserver-trixie), the way the job "fdroid build" of fdroiddata does it.
#   /src = this repository, /out = where the result goes; COMMIT = the full hash to build
set -exo pipefail
id=io.github.kishore2494.dailypulse
source /etc/profile.d/bsenv.sh
export ANDROID_HOME=/opt/android-sdk fdroidserver=/opt/fdroidserver-git
apt-get -qq update; apt-get -qq install -y sudo openjdk-21-jdk-headless git python3-ruamel.yaml > /dev/null
update-alternatives --set java /usr/lib/jvm/java-21-openjdk-amd64/bin/java
git clone -q --depth 1 https://gitlab.com/fdroid/fdroidserver.git $fdroidserver
git -C $home_vagrant/gradlew-fdroid pull -q || true
git clone -q --depth 1 --filter=blob:none --sparse https://gitlab.com/fdroid/fdroiddata.git $home_vagrant/data; cd $home_vagrant/data; git sparse-checkout set config tools schemas srclibs > /dev/null
mkdir -p metadata build logs tmp unsigned; chmod 0600 config.yml config/*.yml
sed "s/COMMIT/$COMMIT/" /src/fdroid/$id.yml > metadata/$id.yml
chown -R vagrant $home_vagrant; git config --system --add safe.directory '*'
# LOCAL=1: from this folder instead of GitHub, for a commit that is not pushed
[ -z "$LOCAL" ] || git config --system url."file:///src/.git".insteadOf https://github.com/kishore2494/daylog.git
fd() { sudo --preserve-env --user vagrant env PATH=$fdroidserver:$(sudo --user vagrant -i printenv PATH) PYTHONPATH=$fdroidserver:$fdroidserver/examples PYTHONUNBUFFERED=true HOME=$home_vagrant GRADLE_USER_HOME=$home_vagrant/.gradle serverwebroot=/tmp "$@"; }
case ${1:-build} in
  lint)
    fd fdroid lint $id
    cp metadata/$id.yml /tmp/before.yml; fd fdroid rewritemeta $id; diff /tmp/before.yml metadata/$id.yml && echo "rewritemeta: nothing to change"
    apt-get -qq install -y python3-pip python3-venv > /dev/null; python3 -m venv /tmp/v; /tmp/v/bin/pip -q install check-jsonschema; /tmp/v/bin/check-jsonschema --schemafile schemas/metadata.json metadata/$id.yml
    apt-get -qq install -y python3-markdown-it jq > /dev/null; fd ./tools/check-fastlane.py $id > /tmp/fastlane.json; jq -r '.[] | .severity + ": " + .description' /tmp/fastlane.json; ! jq -r '.[].severity' /tmp/fastlane.json | grep -vx info
    # a newer version is found by its tag, and the recipe names the newest one
    new=v$(sed -n "s/^CurrentVersion: '\(.*\)'$/\1/p" metadata/$id.yml)
    if [ -z "$(git -C /src tag -l "$new")" ]; then echo "checkupdates: looked at when the tag $new is there"; else cp metadata/$id.yml /tmp/before.yml; fd fdroid checkupdates --auto --allow-dirty -v $id 2>&1 | tail -15; diff /tmp/before.yml metadata/$id.yml && echo "checkupdates: up to date"; fi ;;
  build)
    fd fdroid scanner --verbose --exit-code $id 2>&1 | grep -vE '^[0-9: ,-]+DEBUG: (>|Popen)' | tail -40
    fd fdroid build --verbose --test --refresh-scanner --on-server --no-tarball $id:$(sed -n 's/^    versionCode: //p' metadata/$id.yml | tail -1) 2>&1 | tail -400
    apt-get -qq install -y sudo > /dev/null   # fdroid takes it away after the part of the recipe that may use it
    ls -l tmp; for f in tmp/*.apk; do fd fdroid scanner --verbose --exit-code $f 2>&1 | tail -15; done; ./tools/audit-gradle.py $id || true
    cp tmp/*.apk /out/ ;;
esac
