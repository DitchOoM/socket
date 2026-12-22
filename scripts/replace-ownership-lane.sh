#!/usr/bin/env bash
# Runs the cases of file/.../ReplaceOwnershipContract (what FileSystem.replace does with the owner, group and bits of the file it
# replaces) in Docker containers, one platform per call. Needs root inside the container to make files of other users, so a
# plain test run cannot show these cases; nothing here uses sudo on the host.
#
#   scripts/replace-ownership-lane.sh native|jvm|node
#
# Environment (all required unless said):
#   RUN_IMAGE   a glibc image with sh, mount and setpriv (util-linux)
#   FS_IMAGE    an image with mkfs.vfat (dosfstools), only to make the volume of the no-bits cases
#   CHECKOUT    the folder where the tests were built (read-only in the container)
#   JVM:  JDK_HOME and CLASSPATH_FILE (a file holding the jvmTest runtime classpath)
#   Node: NODE_HOME (a folder with bin/node)
#   MOUNTS      more host folders the command needs, space separated, mounted read-only (e.g. the Gradle cache for the JVM)
# Containers are started with --rm and a name that carries this script's pid; the vfat image goes in a temporary folder that is
# removed at the end.
set -euo pipefail
kind="${1:?native|jvm|node}"
: "${RUN_IMAGE:?}" "${FS_IMAGE:?}" "${CHECKOUT:?}"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

case "$kind" in
  native) cmd="$CHECKOUT/file/build/bin/linuxX64/debugTest/test.kexe --ktest_filter=com.ditchoom.file.PosixReplaceOwnershipTests.*" ; extra="" ;;
  jvm) cmd="$JDK_HOME/bin/java -cp $(cat "$CLASSPATH_FILE") com.ditchoom.file.ReplaceOwnershipMain" ; extra="-v $JDK_HOME:$JDK_HOME:ro" ;;
  node) cmd="$NODE_HOME/bin/node $CHECKOUT/build/js/node_modules/mocha/bin/mocha $CHECKOUT/build/js/packages/socket-file-test/kotlin/socket-file-test.js -g NodeReplaceOwnershipTests" ; extra="-v $NODE_HOME:$NODE_HOME:ro" ;;
  *) echo "unknown kind $kind" >&2; exit 2 ;;
esac
for m in ${MOUNTS:-}; do extra="$extra -v $m:$m:ro"; done

docker run --rm --name "replace-lane-fs-$$" -v "$tmp:/img" "$FS_IMAGE" sh -c 'dd if=/dev/zero of=/img/vfat.img bs=1M count=8 2>/dev/null && mkfs.vfat /img/vfat.img >/dev/null'

# run <case> <docker options> <root setup> <user flags for setpriv>
run() {
  local name="$1" opts="$2" setup="$3" who="$4"
  echo "== $kind: $name"
  # shellcheck disable=SC2086
  docker run --rm --name "replace-lane-$$-${name//:/-}" $opts -v "$CHECKOUT:$CHECKOUT:ro" $extra -v "$tmp:/img" \
    -e REPLACE_CASE="${name%%:*}" -e REPLACE_FILE=/work/f "$RUN_IMAGE" \
    sh -c "set -e; $setup; exec setpriv $who $cmd"
}

run root-keeps "" \
  'mkdir /work; echo old > /work/f; chown 1000:1000 /work/f; chmod 600 /work/f' \
  "--reuid=0 --regid=0 --clear-groups"
run other-owner "" \
  'mkdir /work; chown 1000:1000 /work; echo old > /work/f; chown 1001:1001 /work/f; chmod 644 /work/f' \
  "--reuid=1000 --regid=1000 --clear-groups"
run foreign-group "" \
  'mkdir /work; chown 1000:1000 /work; echo old > /work/f; chown 1000:2000 /work/f; chmod 664 /work/f' \
  "--reuid=1000 --regid=1000 --clear-groups"
# A volume that keeps no real owners or bits: every file there has the mount's owner and mode.
run no-bits:own "--privileged" \
  'mkdir /work; mount -o loop,uid=1000,gid=1000,fmask=0133,dmask=0000 /img/vfat.img /work; echo old > /work/f' \
  "--reuid=1000 --regid=1000 --clear-groups"
run no-bits:foreign "--privileged" \
  'mkdir /work; mount -o loop,uid=0,gid=0,fmask=0000,dmask=0000 /img/vfat.img /work; echo old > /work/f' \
  "--reuid=1000 --regid=1000 --clear-groups"
