if [ "$1" != "search" ]; then
    echo "Error: First argument must be 'search'" >&2
    exit 1
fi

TARGET_DIR=$2
if [[ "$TARGET_DIR" == --* ]]; then
    echo "Error: The absolute path of the folder to check should be next parameter after search" >&2
    exit 1
fi

shift 2

function getAbsoluteDir() {
    if [[ "$1" == --* ]]; then
        return 0
    fi

    CURRENT_DIR=$(pwd)
    ABSOLUTE_DIR="$CURRENT_DIR/$1"
    echo "$ABSOLUTE_DIR"
}

while [[ -n $1 ]]; do
    if [[ "$1" != --* ]]; then
        shift 1
        continue
    fi

    if [[ -z "$2" ]]; then
    	echo "Error: Missing value after parameter $1"
    	exit 1
    fi

    arg=$1
    arg="${arg#--}"
    
    OUTPUT=$(getAbsoluteDir "$2")

    if [[ ! -f "$OUTPUT" ]]; then 
    	touch "$OUTPUT"
    fi

    BASE_OWNER=$(ls -ld "$TARGET_DIR" | awk '{print $3}')
    BASE_GROUP=$(ls -ld "$TARGET_DIR" | awk '{print $4}')

    case "$arg" in
    	3)
			find "$TARGET_DIR" -type f \( ! -user "$BASE_OWNER" -o ! -group "$BASE_GROUP" \) | tee -a $OUTPUT
			echo "3"
		;;
		4)
			echo "4"
			find "$TARGET_DIR" -type f -perm -o+w | tee -a $OUTPUT
		;;
		5)
			echo "5"
			find "$TARGET_DIR" -type f -perm -4000 -perm -o+x | tee -a $OUTPUT
		;;
    esac
    

    shift 2
done