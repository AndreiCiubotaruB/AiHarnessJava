#!/bin/bash

# Check arguments
if [ "$#" -lt 2 ]; then
    echo "Usage: sudo $0 <target_folder> <total_items>"
    exit 1
fi

# Must run as root
if [ "$EUID" -ne 0 ]; then
    echo "Error: Please run as root (e.g., using sudo)."
    exit 1
fi

TARGET_DIR="$1"
TOTAL_ITEMS="$2"

# Create the base folder and 3 subfolders
mkdir -p "$TARGET_DIR"/{diff_owner,writable_others,setuid_exec}

# Check if the filesystem supports Linux permissions (ext4, xfs, btrfs, tmpfs, etc.)
FS_TYPE=$(df -T "$TARGET_DIR" | awk 'NR==2 {print $2}')
case "$FS_TYPE" in
    vfat|exfat|ntfs|fuseblk|msdos)
        echo "Error: '$TARGET_DIR' is on a '$FS_TYPE' filesystem."
        echo "Windows/FAT filesystems do not support Linux chown, chmod 666, or setuid bits."
        echo "Run this script targeting a native Linux path (e.g., /tmp/test_dir or /var/tmp/test_dir)."
        exit 1
        ;;
esac

# Get the current owner and group of the starting folder
BASE_OWNER=$(stat -c '%u' "$TARGET_DIR")
BASE_GROUP=$(stat -c '%g' "$TARGET_DIR")

# Pick a different UID/GID
ALT_OWNER=65534
ALT_GROUP=65534
if [ "$BASE_OWNER" -eq 65534 ]; then
    ALT_OWNER=1000
    ALT_GROUP=1000
fi

# Clear umask so file creation doesn't restrict permissions
umask 000

for (( i=1; i<=TOTAL_ITEMS; i++ )); do
    case $(( i % 3 )) in
        1)
            # 1. Different owner/group than the starting folder
            FILE="$TARGET_DIR/diff_owner/file_$i.txt"
            touch "$FILE"
            chown "$ALT_OWNER:$ALT_GROUP" "$FILE"
            chmod 0644 "$FILE"
            ;;
        2)
            # 2. Writable by others (group and world writable)
            FILE="$TARGET_DIR/writable_others/file_$i.txt"
            touch "$FILE"
            chown "$BASE_OWNER:$BASE_GROUP" "$FILE"
            chmod 0666 "$FILE"
            ;;
        0)
            # 3. Setuid bit set AND executable by others (4755)
            FILE="$TARGET_DIR/setuid_exec/file_$i.sh"
            touch "$FILE"
            # Note: chown MUST happen BEFORE chmod 4755, because chown clears the setuid bit!
            chown "$BASE_OWNER:$BASE_GROUP" "$FILE"
            chmod 4755 "$FILE"
            ;;
    esac
done

echo "Created $TOTAL_ITEMS files across 3 subfolders in '$TARGET_DIR' (Filesystem: $FS_TYPE)."