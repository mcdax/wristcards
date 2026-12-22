# Entry point of the image, run by busybox: workerd, plus a cleaner for the files it leaves behind.
#
# A session deletes its contents itself, but workerd keeps the empty database file (4 KB) of every session id it was
# ever asked for, unknown ones included, and /sessions would fill up. No session is older than 10 minutes, so a
# file that nobody has written to for 15 is a leftover. One with a -wal file next to it is in use.
while busybox sleep 60; do
  busybox find /sessions -name '*.sqlite' ! -name metadata.sqlite -mmin +15 | while read -r file; do
    [ -e "$file-wal" ] || busybox rm -f "$file"
  done
done &
exec workerd serve /relay/selfhost/config.capnp
