#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

fail() {
    printf 'Docker build stopped: %s\n' "$1" >&2
    exit 2
}

check_mount_path() {
    case "$1" in *','*) fail 'Docker mount paths cannot contain commas' ;; esac
}
build_mode=${1:-}
build_repo_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
signing_private_dir=${STREAMING_RADIO_PRIVATE_DIR:-"${HOME:?HOME must be set}/.config/impostor-labs/streaming-radio"}
build_image=${STREAMING_RADIO_DOCKER_IMAGE:-streaming-radio-android:local}
build_output_root="$build_repo_root/dist/docker"
check_mount_path "$build_repo_root"

case "$build_mode" in
    image|verify|bundle|signed-bundle|setup-signing) ;;
    *) fail 'usage: tools/docker-build.sh image|verify|bundle|signed-bundle|setup-signing [keystore-path]' ;;
esac

default_key_source() {
    printf '%s' "${STREAMING_RADIO_KEY_SOURCE:-${HOME:?HOME must be set}/creds/streaming_radio/streaming-radio-upload.p12}"
}

setup_signing() {
    local signing_key_source canonical_repo_root canonical_key_source signing_password signing_password_confirmation
    signing_key_source=${2:-$(default_key_source)}
    [ ! -L "$signing_key_source" ] && [ -f "$signing_key_source" ] && [ -r "$signing_key_source" ] || fail 'keystore must be a readable regular file, not a symlink'
    canonical_repo_root=$(realpath -- "$build_repo_root")
    canonical_key_source=$(realpath -- "$signing_key_source")
    case "$canonical_key_source" in "$canonical_repo_root"/*) fail 'keep the source keystore outside the repository' ;; esac

    canonical_repo_root=$(realpath -- "$build_repo_root")
    [ ! -L "$signing_private_dir" ] || fail 'private signing directory cannot be a symlink'
    signing_private_dir=$(realpath -m -- "$signing_private_dir")
    check_mount_path "$signing_private_dir"
    case "$signing_private_dir" in "$canonical_repo_root"|"$canonical_repo_root"/*) fail 'private signing directory must stay outside the repository' ;; esac
    mkdir -p -- "$signing_private_dir"
    [ ! -L "$signing_private_dir" ] || fail 'private signing directory cannot be a symlink'
    signing_private_dir=$(realpath -- "$signing_private_dir")
    check_mount_path "$signing_private_dir"
    case "$signing_private_dir" in "$canonical_repo_root"|"$canonical_repo_root"/*) fail 'private signing directory must stay outside the repository' ;; esac
    chmod 0700 -- "$signing_private_dir"
    signing_key_target="$signing_private_dir/upload.p12"
    signing_password_target="$signing_private_dir/upload-password"
    for signing_target in "$signing_key_target" "$signing_password_target"; do
        [ ! -e "$signing_target" ] && [ ! -L "$signing_target" ] || fail 'signing setup refuses to overwrite an existing file'
    done

    [ -r /dev/tty ] || fail 'setup-signing requires an interactive terminal'
    IFS= read -r -s -p 'Upload key password: ' signing_password </dev/tty
    printf '\n' >/dev/tty
    IFS= read -r -s -p 'Confirm password: ' signing_password_confirmation </dev/tty
    printf '\n' >/dev/tty
    [ -n "$signing_password" ] && [ "$signing_password" = "$signing_password_confirmation" ] || fail 'passwords were empty or did not match'

    signing_stage_dir=$(mktemp -d "$signing_private_dir/.setup-XXXXXXXX")
    install -m 0600 -- "$signing_key_source" "$signing_stage_dir/upload.p12"
    printf '%s' "$signing_password" > "$signing_stage_dir/upload-password"
    chmod 0600 -- "$signing_stage_dir/upload-password"
    ln -- "$signing_stage_dir/upload.p12" "$signing_key_target"
    signing_key_created=1
    ln -- "$signing_stage_dir/upload-password" "$signing_password_target"
    signing_password_created=1
    signing_setup_committed=1
    rm -rf -- "$signing_stage_dir"
    signing_stage_dir=''
    unset signing_password signing_password_confirmation
    printf 'Signing files saved under %s with mode 0600.\n' "$signing_private_dir"
}

signing_stage_dir=''
signing_key_target=''
signing_password_target=''
signing_key_created=0
signing_password_created=0
signing_setup_committed=0
cleanup_signing() {
    [ -z "$signing_stage_dir" ] || rm -rf -- "$signing_stage_dir"
    if [ "$signing_setup_committed" -eq 0 ]; then
        [ "$signing_key_created" -eq 0 ] || rm -f -- "$signing_key_target"
        [ "$signing_password_created" -eq 0 ] || rm -f -- "$signing_password_target"
    fi
}

if [ "$build_mode" = setup-signing ]; then
    trap cleanup_signing EXIT
    setup_signing "$@"
    trap - EXIT
    exit 0
fi

if [ "$build_mode" = signed-bundle ]; then
    signing_key_file="$signing_private_dir/upload.p12"
    signing_password_file="$signing_private_dir/upload-password"
    if [ ! -e "$signing_key_file" ] && [ ! -L "$signing_key_file" ] &&
       [ ! -e "$signing_password_file" ] && [ ! -L "$signing_password_file" ]; then
        if [ -t 0 ]; then
            bash "$build_repo_root/tools/docker-build.sh" setup-signing
        else
            fail 'signing files are missing; run tools/docker-build.sh setup-signing interactively first'
        fi
    fi
fi

if [ "$build_mode" = image ]; then
    android_license_archive=${ANDROID_LICENSES_TAR:-}
    temporary_license_archive=''
    image_context_dir=$(mktemp -d)
    cleanup_image() {
        rm -rf -- "$image_context_dir"
        [ -z "$temporary_license_archive" ] || rm -f -- "$temporary_license_archive"
    }
    trap cleanup_image EXIT

    if [ -z "$android_license_archive" ]; then
        android_sdk_root=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
        [ -n "$android_sdk_root" ] && [ -d "$android_sdk_root/licenses" ] || fail 'set ANDROID_LICENSES_TAR or ANDROID_SDK_ROOT to an SDK with accepted licenses'
        temporary_license_archive=$(mktemp)
        tar -czf "$temporary_license_archive" -C "$android_sdk_root" licenses
        android_license_archive=$temporary_license_archive
    fi
    check_mount_path "$android_license_archive"
    [ -f "$android_license_archive" ] && [ -r "$android_license_archive" ] || fail 'Android licenses archive is unreadable'
    cp -- "$build_repo_root/docker/Dockerfile" "$image_context_dir/Dockerfile"
    cp -- "$build_repo_root/docker/entrypoint.sh" "$image_context_dir/entrypoint.sh"
    docker build \
        --secret "id=android_licenses,src=$android_license_archive" \
        --tag "$build_image" \
        --file "$image_context_dir/Dockerfile" \
        "$image_context_dir"
    exit 0
fi

command -v docker >/dev/null 2>&1 || fail 'Docker is not installed or not on PATH'
pending_build_dir=''
cleanup_run() {
    build_exit_status=$?
    trap - EXIT
    if [ -n "$pending_build_dir" ]; then
        if [ "$build_mode" = verify ] && [ "$build_exit_status" -ne 0 ]; then
            failed_verify_destination="$build_output_root/failed-verify-${build_run_id:-unknown}"
            if mv -- "$pending_build_dir" "$failed_verify_destination"; then
                pending_build_dir=''
                printf 'Verification failed; evidence retained under %s\n' \
                    "$failed_verify_destination" >&2
            else
                printf 'Verification failed; evidence remains under %s\n' \
                    "$pending_build_dir" >&2
                pending_build_dir=''
            fi
        else
            rm -rf -- "$pending_build_dir"
            pending_build_dir=''
        fi
    fi
    exit "$build_exit_status"
}
trap cleanup_run EXIT

build_user_id=$(id -u)
build_group_id=$(id -g)
gradle_cache_volume="streaming-radio-gradle-cache-$build_user_id"
mkdir -p -- "$build_output_root"
pending_build_dir=$(mktemp -d "$build_output_root/.pending-$build_mode-XXXXXXXX")
build_run_id=${pending_build_dir##*.pending-$build_mode-}

build_container_args=(
    run --rm
    --user "$build_user_id:$build_group_id"
    --cap-drop=ALL
    --security-opt=no-new-privileges
    --mount "type=bind,src=$build_repo_root,dst=/src,readonly"
    --mount "type=bind,src=$pending_build_dir,dst=/out"
    --mount "type=volume,src=$gradle_cache_volume,dst=/gradle-cache"
    --env "MODE=$build_mode"
    --env ORG_GRADLE_PROJECT_phoneTransferApiKey
    --env ORG_GRADLE_PROJECT_phoneTransferDatabaseUrl
    --env ORG_GRADLE_PROJECT_phoneTransferHostingUrl
)

if [ "$build_mode" = signed-bundle ]; then
    [ ! -L "$signing_private_dir" ] && [ -d "$signing_private_dir" ] || fail 'signing directory is missing or unsafe'
    signing_private_dir=$(realpath -- "$signing_private_dir")
    check_mount_path "$signing_private_dir"
    canonical_repo_root=$(realpath -- "$build_repo_root")
    case "$signing_private_dir" in "$canonical_repo_root"|"$canonical_repo_root"/*) fail 'private signing directory must stay outside the repository' ;; esac
    [ "$(stat -c '%u:%a' -- "$signing_private_dir")" = "$build_user_id:700" ] || fail 'signing directory must be caller-owned with mode 0700'
    signing_key_file="$signing_private_dir/upload.p12"
    signing_password_file="$signing_private_dir/upload-password"
    [ ! -L "$signing_key_file" ] && [ -f "$signing_key_file" ] && [ -r "$signing_key_file" ] || fail 'run setup-signing first; keystore is missing or unsafe'
    [ ! -L "$signing_password_file" ] && [ -f "$signing_password_file" ] && [ -r "$signing_password_file" ] || fail 'run setup-signing first; password file is missing or unsafe'
    [ "$(stat -c '%u:%a' -- "$signing_key_file")" = "$build_user_id:600" ] || fail 'keystore must be caller-owned with mode 0600'
    [ "$(stat -c '%u:%a' -- "$signing_password_file")" = "$build_user_id:600" ] || fail 'password file must be caller-owned with mode 0600'
    build_container_args+=(
        --mount "type=bind,src=$signing_key_file,dst=/run/secrets/upload.p12,readonly"
        --mount "type=bind,src=$signing_password_file,dst=/run/secrets/upload-password,readonly"
        --env STREAMING_RADIO_KEYSTORE=/run/secrets/upload.p12
        --env STREAMING_RADIO_KEY_ALIAS=upload
        --env STREAMING_RADIO_STORE_PASSWORD_FILE=/run/secrets/upload-password
        --env STREAMING_RADIO_KEY_PASSWORD_FILE=/run/secrets/upload-password
    )
fi

build_container_args+=("$build_image")
docker "${build_container_args[@]}"
artifact_destination="$build_output_root/$build_mode-$build_run_id"
mv -- "$pending_build_dir" "$artifact_destination"
pending_build_dir=''
printf 'Build artifacts saved under %s\n' "$artifact_destination"
