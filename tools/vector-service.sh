# Extract the directory path and change directory 
MODDIR="${0%/*}"
cd "$MODDIR" || exit 1

# Start the daemon directly in the background within a private mount namespace.
# NOTE: Android's toybox unshare only accepts short flags (-m). The original
# `--propagation slave` is a util-linux option and makes unshare exit with
# "Unknown option 'propagation'", which silently kills the whole framework.
unshare -m "$MODDIR/daemon" --system-server-max-retry=3 "$@" &
