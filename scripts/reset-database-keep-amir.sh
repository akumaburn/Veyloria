#!/bin/bash
# ============================================================
# Veyloria Database Reset Script (preserves the "amir" account)
#
# Rebuilds the local Veyloria database from schema.sql and keeps
# ONLY the "amir" user row plus its user_settings/settings rows.
# Every character, conversation, message, map, party, progression
# row and other gameplay data is deleted, and the application
# caches that would otherwise keep serving the old characters for
# a few minutes are purged too.
#
# TARGET SELECTION
# The target database is resolved exactly the way the backend
# resolves it (DATABASE_HOST / DATABASE_PORT / DATABASE_NAME /
# DATABASE_USER / DATABASE_PASSWORD, defaulting to
# localhost:3306/chatllm). A backend started from this repository
# reads that host database, so resetting anything else (for
# example the Compose container on 3307) leaves the old
# characters visible in the UI.
#
# Set RESET_MYSQL_MODE=docker to run mysql inside the Compose
# MySQL container instead (the containerised stack).
# ============================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(dirname "$SCRIPT_DIR")"
SCHEMA_FILE="$REPO_ROOT/backend/src/main/resources/db/schema.sql"

# Safely extract a value from the repo .env file without sourcing it.
_env_get() {
    local key="$1" value=""
    [ -f "$REPO_ROOT/.env" ] || return 0
    value=$(grep -E "^[[:space:]]*${key}=" "$REPO_ROOT/.env" 2>/dev/null | head -n 1 | cut -d '=' -f 2- | sed -e 's/[[:space:]]*#.*$//' -e 's/[[:space:]]*$//') || true
    if [[ "$value" == \"*\" && ${#value} -ge 2 ]]; then
        value="${value:1:${#value}-2}"
    elif [[ "$value" == \'*\' && ${#value} -ge 2 ]]; then
        value="${value:1:${#value}-2}"
    fi
    printf '%s' "$value"
    return 0
}

# ============================================================
# Configuration
# ============================================================
_ENV_ROOT_PW="$(_env_get MYSQL_ROOT_PASSWORD)"

MYSQL_CONTAINER="${MYSQL_CONTAINER:-chatllm-mysql}"
MYSQL_MODE="${RESET_MYSQL_MODE:-host}"
if [ "${RESET_USE_DOCKER:-false}" = "true" ]; then
    MYSQL_MODE="docker"
fi

case "$MYSQL_MODE" in
    host|docker) ;;
    *)
        echo "Error: RESET_MYSQL_MODE must be 'host' or 'docker' (got '$MYSQL_MODE')."
        exit 1
        ;;
esac

# MariaDB installs its client as both `mysql` (a deprecated shim that writes a
# warning on every call) and `mariadb`. Use the modern names when present so the
# output this script parses is not mixed with that banner. Resolved here so the
# dependency check below validates the binaries that are actually used.
MYSQL_BIN=mysql
MYSQLDUMP_BIN=mysqldump
if [ "$MYSQL_MODE" = "host" ] \
    && command -v mariadb > /dev/null 2>&1 \
    && command -v mariadb-dump > /dev/null 2>&1; then
    MYSQL_BIN=mariadb
    MYSQLDUMP_BIN=mariadb-dump
fi

# Mirror application.properties:
#   quarkus.datasource.reactive.url=mysql://${DATABASE_HOST:localhost}:${DATABASE_PORT:3306}/${DATABASE_NAME:chatllm}
# The .env DB_HOST/DB_PORT entries are Compose service coordinates for the
# containerised backend and are deliberately NOT consulted here: a backend
# started from this repository resolves DATABASE_*, which defaults to the host
# server. Using DB_HOST would silently point this script at the container.
DB_HOST="${DATABASE_HOST:-$(_env_get DATABASE_HOST)}"
DB_HOST="${DB_HOST:-localhost}"
DB_PORT="${DATABASE_PORT:-$(_env_get DATABASE_PORT)}"
DB_PORT="${DB_PORT:-3306}"
DB_NAME="${DATABASE_NAME:-$(_env_get DATABASE_NAME)}"
DB_NAME="${DB_NAME:-chatllm}"

if [ "$MYSQL_MODE" = "docker" ]; then
    DB_USER="${RESET_DB_USER:-root}"
    DB_PASSWORD="${RESET_DB_PASSWORD:-${_ENV_ROOT_PW:-rootpassword}}"
else
    DB_USER="${RESET_DB_USER:-${DATABASE_USER:-$(_env_get DATABASE_USER)}}"
    DB_USER="${DB_USER:-chatllm}"
    DB_PASSWORD="${RESET_DB_PASSWORD:-${DATABASE_PASSWORD:-$(_env_get DATABASE_PASSWORD)}}"
    DB_PASSWORD="${DB_PASSWORD:-chatllm}"
fi

PRESERVE_USER="${PRESERVE_USERNAME:-amir}"
ASSUME_YES="${RESET_ASSUME_YES:-false}"
CHECK_ONLY="${RESET_CHECK_ONLY:-false}"
KEEP_SEEDS="${RESET_KEEP_SEEDS:-true}"
SKIP_REDIS="${RESET_SKIP_REDIS:-false}"
ALLOW_REMOTE="${RESET_ALLOW_REMOTE:-false}"

REDIS_HOST="${REDIS_HOST:-localhost}"
REDIS_PORT="${REDIS_PORT:-6379}"
REDIS_PASSWORD="${REDIS_PASSWORD:-$(_env_get REDIS_PASSWORD)}"
REDIS_DATABASE="${REDIS_DATABASE:-$(_env_get REDIS_DATABASE)}"
REDIS_DATABASE="${REDIS_DATABASE:-0}"

# Colors for output
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
CYAN='\033[0;36m'
NC='\033[0m' # No Color

echo -e "${YELLOW}============================================================${NC}"
echo -e "${YELLOW}Veyloria Database Reset (preserves '${PRESERVE_USER}' account)${NC}"
echo -e "${YELLOW}============================================================${NC}"
echo ""

# ============================================================
# Validation
# ============================================================
echo -e "${CYAN}Configuration:${NC}"
if [ "$MYSQL_MODE" = "docker" ]; then
    echo "  Mode: docker (container: $MYSQL_CONTAINER)"
else
    echo "  Mode: host MySQL"
    echo "  Host: $DB_HOST:$DB_PORT"
fi
echo "  Database: $DB_NAME"
echo "  MySQL user: $DB_USER"
echo "  Schema file: $SCHEMA_FILE"
echo "  Preserved account: $PRESERVE_USER"
echo "  Keep built-in seed rows: $KEEP_SEEDS"
if [ "$SKIP_REDIS" = "true" ]; then
    echo "  Application cache purge: disabled (RESET_SKIP_REDIS=true)"
fi
echo ""

if ! [[ "$DB_NAME" =~ ^[A-Za-z0-9_-]+$ ]]; then
    echo -e "${RED}Error: DATABASE_NAME contains unsupported characters.${NC}"
    exit 1
fi

if ! [[ "$PRESERVE_USER" =~ ^[A-Za-z0-9_.-]+$ ]]; then
    echo -e "${RED}Error: PRESERVE_USERNAME contains unsupported characters.${NC}"
    exit 1
fi

if ! [[ "$DB_PORT" =~ ^[0-9]+$ ]]; then
    echo -e "${RED}Error: DATABASE_PORT must be numeric.${NC}"
    exit 1
fi

if ! [[ "$REDIS_DATABASE" =~ ^[0-9]+$ ]]; then
    echo -e "${RED}Error: REDIS_DATABASE must be numeric.${NC}"
    exit 1
fi

if [ "$KEEP_SEEDS" != "true" ] && [ "$KEEP_SEEDS" != "false" ]; then
    echo -e "${RED}Error: RESET_KEEP_SEEDS must be 'true' or 'false'.${NC}"
    exit 1
fi

if [ "$MYSQL_MODE" = "host" ]; then
    case "$DB_HOST" in
        localhost|127.0.0.1|::1|0.0.0.0) ;;
        *)
            if [ "$ALLOW_REMOTE" != "true" ]; then
                echo -e "${RED}Error: DATABASE_HOST is '$DB_HOST', which is not a loopback address.${NC}"
                echo -e "${RED}This script destroys data. Set RESET_ALLOW_REMOTE=true to allow a remote host.${NC}"
                exit 1
            fi
            ;;
    esac
fi

required_cmds=(mktemp grep cat awk sed head cut tr wc date)
if [ "$MYSQL_MODE" = "docker" ]; then
    required_cmds+=(docker)
else
    required_cmds+=("$MYSQL_BIN" "$MYSQLDUMP_BIN")
fi

for required_cmd in "${required_cmds[@]}"; do
    if ! command -v "$required_cmd" > /dev/null 2>&1; then
        echo -e "${RED}Error: required command not found: $required_cmd${NC}"
        exit 1
    fi
done

if [ "$MYSQL_MODE" = "docker" ]; then
    if ! docker ps --format '{{.Names}}' 2>/dev/null | grep -qxF "$MYSQL_CONTAINER"; then
        echo -e "${RED}Error: container '$MYSQL_CONTAINER' is not running.${NC}"
        exit 1
    fi
fi

if [ ! -f "$SCHEMA_FILE" ]; then
    echo -e "${RED}Error: Schema file not found at: $SCHEMA_FILE${NC}"
    exit 1
fi

SCHEMA_SIZE=$(wc -c < "$SCHEMA_FILE" | tr -d '[:space:]')
echo -e "${CYAN}Schema file size: ${SCHEMA_SIZE} bytes${NC}"
if [ "$SCHEMA_SIZE" -lt 100 ]; then
    echo -e "${RED}Error: Schema file appears to be empty or too small${NC}"
    exit 1
fi

echo ""

# ============================================================
# Client helpers
#
# db_exec and db_dump do NOT attach a stdin stream. `docker exec -i`
# forwards the caller's stdin into the container, so the first such call
# made from a `while read` loop that is feeding table names drains the
# loop and silently stops it after one iteration. Only db_exec_stdin,
# used where SQL really is piped in, passes -i.
# ============================================================
db_exec() {
    if [ "$MYSQL_MODE" = "docker" ]; then
        docker exec -e MYSQL_PWD="$DB_PASSWORD" "$MYSQL_CONTAINER" mysql --default-character-set=utf8mb4 -u "$DB_USER" "$@"
    else
        MYSQL_PWD="$DB_PASSWORD" "$MYSQL_BIN" --protocol=TCP --default-character-set=utf8mb4 -h "$DB_HOST" -P "$DB_PORT" -u "$DB_USER" "$@"
    fi
}

db_exec_stdin() {
    if [ "$MYSQL_MODE" = "docker" ]; then
        docker exec -i -e MYSQL_PWD="$DB_PASSWORD" "$MYSQL_CONTAINER" mysql --default-character-set=utf8mb4 -u "$DB_USER" "$@"
    else
        MYSQL_PWD="$DB_PASSWORD" "$MYSQL_BIN" --protocol=TCP --default-character-set=utf8mb4 -h "$DB_HOST" -P "$DB_PORT" -u "$DB_USER" "$@"
    fi
}

db_dump() {
    if [ "$MYSQL_MODE" = "docker" ]; then
        docker exec -e MYSQL_PWD="$DB_PASSWORD" "$MYSQL_CONTAINER" mysqldump --default-character-set=utf8mb4 -u "$DB_USER" "$@"
    else
        MYSQL_PWD="$DB_PASSWORD" "$MYSQLDUMP_BIN" --protocol=TCP --default-character-set=utf8mb4 -h "$DB_HOST" -P "$DB_PORT" -u "$DB_USER" "$@"
    fi
}

_table_exists() {
    local tbl="$1" found
    if ! found=$(db_exec -N -e "
        SELECT COUNT(*) FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = '$DB_NAME' AND TABLE_NAME = '$tbl';
    " | tr -d '[:space:]'); then
        return 2
    fi
    [ "$found" = "1" ]
}

_column_exists() {
    local tbl="$1" col="$2" found
    if ! found=$(db_exec -N -e "
        SELECT COUNT(*) FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = '$DB_NAME' AND TABLE_NAME = '$tbl' AND COLUMN_NAME = '$col';
    " | tr -d '[:space:]'); then
        return 2
    fi
    [ "$found" = "1" ]
}

_table_count() {
    local tbl="$1" cnt
    if cnt=$(db_exec -N -e "SELECT COUNT(*) FROM \`$DB_NAME\`.\`$tbl\`;" 2>/dev/null | tr -d '[:space:]'); then
        printf '%s' "$cnt"
    else
        printf 'unknown'
    fi
}

# ============================================================
# Connectivity
# ============================================================
echo -e "${CYAN}Checking MySQL connectivity...${NC}"
if ! db_exec -e "SELECT 1;" > /dev/null 2>&1; then
    echo -e "${RED}Error: Cannot connect to MySQL as $DB_USER.${NC}"
    if [ "$MYSQL_MODE" = "docker" ]; then
        echo -e "${RED}The container '$MYSQL_CONTAINER' is running, but MySQL rejected those credentials.${NC}"
        echo -e "${RED}Check MYSQL_ROOT_PASSWORD in .env, or override RESET_DB_USER / RESET_DB_PASSWORD.${NC}"
    else
        echo -e "${RED}Verify that MySQL is running at $DB_HOST:$DB_PORT and that the credentials are correct.${NC}"
        echo -e "${RED}Override with RESET_DB_USER / RESET_DB_PASSWORD, or DATABASE_USER / DATABASE_PASSWORD.${NC}"
        if command -v docker > /dev/null 2>&1 \
            && docker ps --format '{{.Names}}' 2>/dev/null | grep -qxF "$MYSQL_CONTAINER"; then
            echo -e "${YELLOW}The Compose MySQL container '$MYSQL_CONTAINER' is running on 127.0.0.1:3307.${NC}"
            echo -e "${YELLOW}That is a different database from the one a backend started from this repository reads.${NC}"
            echo -e "${YELLOW}Use RESET_MYSQL_MODE=docker only if your application runs in Compose.${NC}"
        fi
    fi
    exit 1
fi
echo -e "${GREEN}Connected to MySQL successfully.${NC}"
echo ""

DB_EXISTS=""
if ! DB_EXISTS=$(db_exec -N -e "
    SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = '$DB_NAME';
" | tr -d '[:space:]'); then
    echo -e "${RED}Error: Failed to query MySQL for database existence.${NC}"
    exit 1
fi

if [ -z "$DB_EXISTS" ]; then
    echo -e "${YELLOW}Database '$DB_NAME' does not exist. It will be created fresh.${NC}"
    echo ""
fi

# ============================================================
# Locate the preserved account in the target database
# ============================================================
PRESERVE_USER_UUID=""
if [ -n "$DB_EXISTS" ]; then
    if _table_exists "user"; then
        if ! PRESERVE_USER_UUID=$(db_exec -N -e "
            SELECT userUUID FROM \`$DB_NAME\`.user WHERE username = '$PRESERVE_USER';
        " | tr -d '[:space:]'); then
            echo -e "${RED}Error: Failed to query the user table for '${PRESERVE_USER}'. Aborting to avoid data loss.${NC}"
            exit 1
        fi
    else
        echo -e "${CYAN}No user table present in '$DB_NAME'; nothing to preserve.${NC}"
    fi
fi

if [ -n "$PRESERVE_USER_UUID" ]; then
    if ! [[ "$PRESERVE_USER_UUID" =~ ^[A-Za-z0-9-]+$ ]]; then
        echo -e "${RED}Error: Unexpected userUUID format for '${PRESERVE_USER}': $PRESERVE_USER_UUID${NC}"
        exit 1
    fi
    echo -e "${CYAN}Found account '$PRESERVE_USER' (UUID: $PRESERVE_USER_UUID). It will be preserved.${NC}"
else
    echo -e "${YELLOW}Account '$PRESERVE_USER' not found in '$DB_NAME'. Nothing to preserve.${NC}"
fi
echo ""

# ============================================================
# Pre-reset summary
# ============================================================
if [ -n "$DB_EXISTS" ]; then
    echo -e "${CYAN}Current data in '$DB_NAME':${NC}"
    echo "  Users: $(_table_count user)"
    echo "  Characters: $(_table_count character)"
    echo "  Conversations: $(_table_count conversation)"
    echo "  Messages: $(_table_count message)"
    echo ""
fi

# ============================================================
# Redis (application cache) target resolution
# ============================================================
REDIS_READY=false
if [ "$SKIP_REDIS" != "true" ]; then
    if ! command -v redis-cli > /dev/null 2>&1; then
        echo -e "${YELLOW}redis-cli not found: cached characters can survive up to 10 minutes.${NC}"
    else
        _redis_ping() {
            local host="$1" port="$2" pass="$3"
            if [ -n "$pass" ]; then
                REDISCLI_AUTH="$pass" redis-cli -h "$host" -p "$port" -n "$REDIS_DATABASE" PING 2>/dev/null | grep -q PONG
            else
                redis-cli -h "$host" -p "$port" -n "$REDIS_DATABASE" PING 2>/dev/null | grep -q PONG
            fi
        }
        # Try the configured target, then the local default with and without the
        # configured password. .env carries Compose service names ("redis") that
        # do not resolve from the host.
        for candidate in "${REDIS_HOST}:${REDIS_PORT}:${REDIS_PASSWORD}" \
                           "localhost:${REDIS_PORT}:${REDIS_PASSWORD}" \
                           "localhost:6379:" \
                           "localhost:6379:${REDIS_PASSWORD}"; do
            cand_host="${candidate%%:*}"
            cand_rest="${candidate#*:}"
            cand_port="${cand_rest%%:*}"
            cand_pass="${cand_rest#*:}"
            if _redis_ping "$cand_host" "$cand_port" "$cand_pass"; then
                REDIS_HOST="$cand_host"
                REDIS_PORT="$cand_port"
                REDIS_PASSWORD="$cand_pass"
                REDIS_READY=true
                break
            fi
        done
        if [ "$REDIS_READY" = true ]; then
            echo -e "${CYAN}Redis cache to purge: $REDIS_HOST:$REDIS_PORT (database $REDIS_DATABASE)${NC}"
        else
            echo -e "${YELLOW}Could not reach Redis: cached characters can survive up to 10 minutes.${NC}"
            echo -e "${YELLOW}Purge manually with: redis-cli --scan --pattern 'cache:*' | xargs -r redis-cli DEL${NC}"
        fi
        echo ""
    fi
fi

if [ "$CHECK_ONLY" = "true" ]; then
    echo -e "${GREEN}Check-only mode: connectivity, target detection and account lookup succeeded. No changes were made.${NC}"
    exit 0
fi

# ============================================================
# Confirmation
# ============================================================
if [ "$MYSQL_MODE" = "docker" ]; then
    TARGET_DESC="container '$MYSQL_CONTAINER' / database '$DB_NAME'"
else
    TARGET_DESC="$DB_HOST:$DB_PORT / database '$DB_NAME'"
fi

echo -e "${RED}WARNING: This will DELETE ALL DATA in $TARGET_DESC!${NC}"
echo -e "${RED}All characters, conversations, messages, maps, parties, progression and other data will be wiped.${NC}"
if [ -n "$PRESERVE_USER_UUID" ]; then
    echo -e "${RED}Preserved: ONLY the '$PRESERVE_USER' user row plus its user_settings/settings rows.${NC}"
else
    echo -e "${RED}No account will be preserved.${NC}"
fi
echo ""

if [ "$ASSUME_YES" = "true" ]; then
    REPLY="y"
else
    REPLY=""
    read -p "Are you sure you want to continue? (y/N) " -n 1 -r || true
    echo ""
fi

if [[ ! $REPLY =~ ^[Yy]$ ]]; then
    echo -e "${YELLOW}Operation cancelled.${NC}"
    exit 0
fi

# ============================================================
# Temporary files
# ============================================================
# The preserved-account dump is written under backups/ (git-ignored) and kept:
# if applying the schema fails after every table has been dropped, the EXIT trap
# must not take the only remaining copy of the account with it.
BACKUP_DIR="$REPO_ROOT/backups"
mkdir -p "$BACKUP_DIR"
PRESERVE_DUMP_FILE=""
DROP_SQL_FILE=""
VERIFY_SQL_FILE=""
CLIENT_ERR_FILE=""
cleanup() {
    local tmp_file
    for tmp_file in "$DROP_SQL_FILE" "$VERIFY_SQL_FILE" "$CLIENT_ERR_FILE"; do
        if [ -n "$tmp_file" ] && [ -f "$tmp_file" ]; then
            rm -f "$tmp_file"
        fi
    done
}
trap cleanup EXIT

# ============================================================
# Step 1: Save the preserved account rows
# ============================================================
echo ""
echo -e "${YELLOW}Step 1: Saving '${PRESERVE_USER}' account...${NC}"

if [ -n "$PRESERVE_USER_UUID" ]; then
    PRESERVE_DUMP_FILE="$BACKUP_DIR/${PRESERVE_USER}-account-$(date +%Y%m%d-%H%M%S).sql"

    if ! db_dump \
        --replace \
        --single-transaction \
        --skip-lock-tables \
        --complete-insert \
        --no-create-info \
        --skip-add-drop-table \
        --skip-comments \
        --skip-triggers \
        --where="username='$PRESERVE_USER'" \
        "$DB_NAME" user > "$PRESERVE_DUMP_FILE" 2>/dev/null \
        || [ ! -s "$PRESERVE_DUMP_FILE" ]; then
        echo -e "${RED}Error: Could not dump the '${PRESERVE_USER}' account. Aborting to avoid data loss.${NC}"
        rm -f "$PRESERVE_DUMP_FILE"
        PRESERVE_DUMP_FILE=""
        exit 1
    fi
    echo -e "${GREEN}Account '${PRESERVE_USER}' user row saved to a temporary file.${NC}"

    # Preserve the account's settings rows as well: they are local preferences,
    # not gameplay content.
    for spec in "user_settings fk_userUUID" "settings userId"; do
        table="${spec% *}"
        column="${spec#* }"
        optional_file="$(mktemp "${TMPDIR:-/tmp}/veyloria-preserve-opt-XXXXXX.sql")"

        optional_rows=0
        if _table_exists "$table" \
            && db_dump \
                --replace \
                --single-transaction \
                --skip-lock-tables \
                --complete-insert \
                --no-create-info \
                --skip-add-drop-table \
                --skip-comments \
                --skip-triggers \
                --where="$column='$PRESERVE_USER_UUID'" \
                "$DB_NAME" "$table" > "$optional_file" 2>/dev/null; then
            # mysqldump writes its session preamble even when the WHERE clause
            # matches nothing, so a non-empty file does not mean a saved row.
            # Count the data statements instead of trusting the file size.
            optional_rows=$(grep -cE '^(REPLACE|INSERT) INTO' "$optional_file" 2>/dev/null || true)
            optional_rows="${optional_rows:-0}"
        fi

        if [ "$optional_rows" -gt 0 ]; then
            cat "$optional_file" >> "$PRESERVE_DUMP_FILE"
            echo -e "${GREEN}Preserved '${PRESERVE_USER}' ${table} row(s): ${optional_rows}.${NC}"
        else
            echo -e "${CYAN}No ${table} row(s) to preserve for '${PRESERVE_USER}'.${NC}"
        fi

        rm -f "$optional_file"
    done
else
    echo -e "${CYAN}No account to save. Skipping.${NC}"
fi

# ============================================================
# Step 2: Drop every existing table and view
#
# schema.sql drops and recreates only the tables it defines. Dropping every
# table and view first guarantees that a table no longer in the schema cannot
# keep serving old characters.
# ============================================================
echo ""
echo -e "${YELLOW}Step 2: Dropping existing tables...${NC}"

DROPPED_OBJECTS=0
if [ -n "$DB_EXISTS" ]; then
    if ! OBJECT_LIST=$(db_exec -N -e "
        SELECT TABLE_NAME, TABLE_TYPE
        FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = '$DB_NAME'
        ORDER BY TABLE_TYPE DESC, TABLE_NAME;
    "); then
        echo -e "${RED}Error: Failed to list tables to drop.${NC}"
        exit 1
    fi

    DROP_SQL_FILE=$(mktemp "${TMPDIR:-/tmp}/veyloria-drop-XXXXXX.sql")
    {
        echo "SET FOREIGN_KEY_CHECKS=0;"
        while IFS=$'\t' read -r OBJECT_NAME OBJECT_TYPE; do
            [ -z "$OBJECT_NAME" ] && continue
            if ! [[ "$OBJECT_NAME" =~ ^[A-Za-z0-9_]+$ ]]; then
                echo -e "${RED}Error: Unexpected object name '$OBJECT_NAME'. Aborting to avoid data loss.${NC}" >&2
                exit 1
            fi
            if [ "$OBJECT_TYPE" = "VIEW" ]; then
                printf 'DROP VIEW IF EXISTS `%s`;\n' "$OBJECT_NAME"
            else
                printf 'DROP TABLE IF EXISTS `%s`;\n' "$OBJECT_NAME"
            fi
            DROPPED_OBJECTS=$((DROPPED_OBJECTS + 1))
        done <<< "$OBJECT_LIST"
        echo "SET FOREIGN_KEY_CHECKS=1;"
    } > "$DROP_SQL_FILE"

    if ! DROP_OUTPUT=$(db_exec_stdin "$DB_NAME" < "$DROP_SQL_FILE" 2>&1); then
        echo -e "${RED}Error: Failed to drop existing tables.${NC}"
        printf '%s\n' "$DROP_OUTPUT" || true
        exit 1
    fi
    echo -e "${GREEN}Dropped $DROPPED_OBJECTS table(s)/view(s).${NC}"
else
    echo -e "${CYAN}Nothing to drop.${NC}"
fi

# ============================================================
# Step 3: Recreate the schema
#
# The database itself is recreated only if it is missing: DROP DATABASE needs a
# privilege the application user does not have, and dropping every table is
# equivalent while keeping the schema grants intact.
# ============================================================
echo ""
echo -e "${YELLOW}Step 3: Applying schema...${NC}"

if ! CREATE_OUTPUT=$(db_exec -e "
    CREATE DATABASE IF NOT EXISTS \`$DB_NAME\` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
" 2>&1); then
    echo -e "${RED}Failed to ensure database '$DB_NAME' exists.${NC}"
    printf '%s\n' "$CREATE_OUTPUT" || true
    exit 1
fi

if ! MYSQL_OUTPUT=$({
    echo "SET FOREIGN_KEY_CHECKS=0;"
    cat "$SCHEMA_FILE"
    echo "SET FOREIGN_KEY_CHECKS=1;"
} | db_exec_stdin "$DB_NAME" 2>&1); then
    echo ""
    echo -e "${RED}Failed to apply schema.${NC}"
    printf '%s\n' "$MYSQL_OUTPUT" || true
    exit 1
fi
if [ -n "$MYSQL_OUTPUT" ]; then
    printf '%s\n' "$MYSQL_OUTPUT" || true
fi
echo -e "${GREEN}Schema applied successfully.${NC}"

# ============================================================
# Step 4: Optionally drop the schema's built-in seed rows
# ============================================================
if [ "$KEEP_SEEDS" = "false" ]; then
    echo ""
    echo -e "${YELLOW}Step 4: Removing built-in seed rows (RESET_KEEP_SEEDS=false)...${NC}"
    if ! SEED_OUTPUT=$(db_exec "$DB_NAME" -e "
        SET FOREIGN_KEY_CHECKS=0;
        DELETE FROM \`$DB_NAME\`.\`character\`;
        DELETE FROM \`$DB_NAME\`.story_template;
        DELETE FROM \`$DB_NAME\`.achievement;
        DELETE FROM \`$DB_NAME\`.comfyui_workflow;
        SET FOREIGN_KEY_CHECKS=1;
    " 2>&1); then
        echo -e "${RED}Failed to remove built-in seed rows.${NC}"
        printf '%s\n' "$SEED_OUTPUT" || true
        exit 1
    fi
    echo -e "${GREEN}Built-in seed rows removed.${NC}"
else
    echo ""
    echo -e "${CYAN}Step 4: Keeping schema built-in rows (default assistant, story templates, achievements, workflow templates).${NC}"
fi

# ============================================================
# Step 5: Restore the preserved account
# ============================================================
echo ""
echo -e "${YELLOW}Step 5: Restoring '${PRESERVE_USER}' account...${NC}"

if [ -n "$PRESERVE_DUMP_FILE" ]; then
    if ! RESTORE_OUTPUT=$({
        echo "SET FOREIGN_KEY_CHECKS=0;"
        cat "$PRESERVE_DUMP_FILE"
        echo "SET FOREIGN_KEY_CHECKS=1;"
    } | db_exec_stdin "$DB_NAME" 2>&1); then
        echo -e "${RED}Failed to restore the '${PRESERVE_USER}' account.${NC}"
        printf '%s\n' "$RESTORE_OUTPUT" || true
        exit 1
    fi

    # The referenced conversation no longer exists; clear the pointer so the
    # account does not start on a dangling conversation id.
    if _column_exists "user" "currentConversationId"; then
        if ! db_exec -e "
            UPDATE \`$DB_NAME\`.user
            SET currentConversationId = NULL
            WHERE username = '$PRESERVE_USER';
        "; then
            echo -e "${RED}Failed to clear currentConversationId for the restored account.${NC}"
            exit 1
        fi
    fi

    if ! db_exec "$DB_NAME" -e "
        SET FOREIGN_KEY_CHECKS=0;
        DELETE FROM \`$DB_NAME\`.settings WHERE userId <> '$PRESERVE_USER_UUID';
        DELETE FROM \`$DB_NAME\`.user_settings WHERE fk_userUUID <> '$PRESERVE_USER_UUID';
        DELETE FROM \`$DB_NAME\`.user WHERE userUUID <> '$PRESERVE_USER_UUID';
        SET FOREIGN_KEY_CHECKS=1;
    "; then
        echo -e "${RED}Failed to remove non-preserved account rows.${NC}"
        exit 1
    fi

    echo -e "${GREEN}Account '${PRESERVE_USER}' restored successfully.${NC}"
else
    echo -e "${CYAN}No account to restore. Skipping.${NC}"
fi

# ============================================================
# Step 6: Purge the application cache
#
# The backend serves characters, conversations, messages and settings from
# Redis (cache:character:<id>, TTL 600s, and friends). Left in place, those
# entries keep the old characters visible after a correct database wipe.
# ============================================================
echo ""
echo -e "${YELLOW}Step 6: Purging application caches...${NC}"

REDIS_PURGED=0
if [ "$SKIP_REDIS" = "true" ]; then
    echo -e "${CYAN}Skipped (RESET_SKIP_REDIS=true).${NC}"
elif [ "$REDIS_READY" != true ]; then
    echo -e "${YELLOW}Skipped: no reachable Redis. Cached rows expire within 10 minutes.${NC}"
else
    _redis_cmd() {
        if [ -n "$REDIS_PASSWORD" ]; then
            REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" -n "$REDIS_DATABASE" "$@"
        else
            redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" -n "$REDIS_DATABASE" "$@"
        fi
    }
    # Every key namespace the backend writes: entity caches, sessions, presence
    # and typing indicators all describe rows that no longer exist.
    for pattern in 'cache:*' 'session:*' 'presence:*' 'typing:*'; do
        while IFS= read -r cache_key; do
            [ -z "$cache_key" ] && continue
            if _redis_cmd DEL "$cache_key" > /dev/null 2>&1; then
                REDIS_PURGED=$((REDIS_PURGED + 1))
            fi
        done < <(_redis_cmd --scan --pattern "$pattern" 2>/dev/null || true)
    done
    echo -e "${GREEN}Deleted $REDIS_PURGED cached key(s) from $REDIS_HOST:$REDIS_PORT.${NC}"
fi

# ============================================================
# Step 7: Verify
# ============================================================
echo ""
echo -e "${YELLOW}Step 7: Verifying...${NC}"

if ! TABLE_LIST=$(db_exec -N -e "
    SELECT TABLE_NAME FROM information_schema.TABLES
    WHERE TABLE_SCHEMA = '$DB_NAME' AND TABLE_TYPE = 'BASE TABLE'
    ORDER BY TABLE_NAME;
"); then
    echo -e "${RED}Error: Failed to list tables for verification.${NC}"
    exit 1
fi

VERIFY_SQL_FILE=$(mktemp "${TMPDIR:-/tmp}/veyloria-verify-XXXXXX.sql")
{
    while IFS= read -r TABLE_NAME; do
        [ -z "$TABLE_NAME" ] && continue
        if ! [[ "$TABLE_NAME" =~ ^[A-Za-z0-9_]+$ ]]; then
            echo -e "${RED}Error: Unexpected table name '$TABLE_NAME'.${NC}" >&2
            exit 1
        fi
        printf 'SELECT "%s", COUNT(*) FROM `%s`;\n' "$TABLE_NAME" "$TABLE_NAME"
    done <<< "$TABLE_LIST"
} > "$VERIFY_SQL_FILE"

# stderr is kept out of the parsed output: client banners and warnings would
# otherwise be read as table names and counts.
CLIENT_ERR_FILE=$(mktemp "${TMPDIR:-/tmp}/veyloria-client-XXXXXX.err")
if ! VERIFY_ROWS=$(db_exec_stdin -N "$DB_NAME" < "$VERIFY_SQL_FILE" 2>"$CLIENT_ERR_FILE"); then
    echo -e "${RED}Error: Failed to count rows after the reset.${NC}"
    cat "$CLIENT_ERR_FILE" || true
    exit 1
fi

FAILED=0
PRESERVED_TABLES=" user user_settings settings "
SEEDED_TABLES=" character story_template achievement comfyui_workflow "

echo -e "${CYAN}Rows remaining per table:${NC}"
while IFS=$'\t' read -r TABLE_NAME cnt; do
    [ -z "$TABLE_NAME" ] && continue
    printf '  %-28s %s\n' "$TABLE_NAME" "$cnt"
done <<< "$VERIFY_ROWS"
echo ""

# Every table that is neither preserved nor part of the schema's built-in seed
# set must be empty.
while IFS=$'\t' read -r TABLE_NAME cnt; do
    [ -z "$TABLE_NAME" ] && continue
    case " $PRESERVED_TABLES " in *" $TABLE_NAME "*) continue ;; esac
    case " $SEEDED_TABLES " in *" $TABLE_NAME "*) continue ;; esac
    if [ "$cnt" != "0" ]; then
        echo -e "${RED}Error: table '$TABLE_NAME' still contains $cnt row(s).${NC}"
        FAILED=1
    fi
done <<< "$VERIFY_ROWS"

# Conversations and messages hold the history the reset exists to remove.
for required_empty in conversation message; do
    cnt=$(printf '%s\n' "$VERIFY_ROWS" | awk -F'\t' -v t="$required_empty" '$1 == t { print $2 }')
    if [ -z "$cnt" ]; then
        echo -e "${RED}Error: table '$required_empty' is missing after the reset.${NC}"
        FAILED=1
    elif [ "$cnt" != "0" ]; then
        echo -e "${RED}Error: $required_empty rows were not wiped! Found $cnt row(s).${NC}"
        FAILED=1
    fi
done

# Characters: only schema-seeded defaults may remain (none when seeds are dropped).
if _table_exists "character"; then
    if ! CHAR_TOTAL=$(db_exec -N -e "SELECT COUNT(*) FROM \`$DB_NAME\`.\`character\`;" | tr -d '[:space:]'); then
        echo -e "${RED}Error: Could not count characters after the reset.${NC}"
        FAILED=1
        CHAR_TOTAL=""
    fi
    if ! CHAR_DEFAULTS=$(db_exec -N -e "SELECT COUNT(*) FROM \`$DB_NAME\`.\`character\` WHERE isDefault = TRUE;" | tr -d '[:space:]'); then
        echo -e "${RED}Error: Could not count default characters after the reset.${NC}"
        FAILED=1
        CHAR_DEFAULTS=""
    fi
    if [ -n "$CHAR_TOTAL" ] && [ -n "$CHAR_DEFAULTS" ] && [ "$CHAR_TOTAL" != "$CHAR_DEFAULTS" ]; then
        echo -e "${RED}Error: $((CHAR_TOTAL - CHAR_DEFAULTS)) non-default character row(s) survived the reset.${NC}"
        FAILED=1
    fi
    if [ "$KEEP_SEEDS" = "false" ] && [ -n "$CHAR_TOTAL" ] && [ "$CHAR_TOTAL" != "0" ]; then
        echo -e "${RED}Error: Expected no characters, found $CHAR_TOTAL.${NC}"
        FAILED=1
    fi
fi

# Seed tables may keep their built-in definitions only.
for seeded in story_template achievement comfyui_workflow; do
    if _table_exists "$seeded"; then
        if ! NON_BUILTIN=$(db_exec -N -e "SELECT COUNT(*) FROM \`$DB_NAME\`.\`$seeded\` WHERE isBuiltIn = FALSE;" | tr -d '[:space:]'); then
            echo -e "${RED}Error: Could not verify the built-in rows of '$seeded'.${NC}"
            FAILED=1
        elif [ "$NON_BUILTIN" != "0" ]; then
            echo -e "${RED}Error: '$seeded' still holds $NON_BUILTIN non-built-in row(s).${NC}"
            FAILED=1
        fi
    fi
done

# The preserved account.
USER_COUNT=$(printf '%s\n' "$VERIFY_ROWS" | awk -F'\t' '$1 == "user" { print $2 }')
if [ -z "$USER_COUNT" ]; then
    echo -e "${RED}Error: the user table is missing after the reset.${NC}"
    FAILED=1
elif [ -n "$PRESERVE_USER_UUID" ]; then
    if [ "$USER_COUNT" != "1" ]; then
        echo -e "${RED}Error: Expected exactly 1 user row for '$PRESERVE_USER', found $USER_COUNT.${NC}"
        FAILED=1
    fi
    if ! RESTORED_USER=$(db_exec -N -e "SELECT userUUID FROM \`$DB_NAME\`.user WHERE username = '$PRESERVE_USER';" | tr -d '[:space:]'); then
        echo -e "${RED}Error: Failed to verify the restored account.${NC}"
        FAILED=1
    elif [ "$RESTORED_USER" != "$PRESERVE_USER_UUID" ]; then
        echo -e "${RED}Error: Account '$PRESERVE_USER' was not restored with its original UUID.${NC}"
        FAILED=1
    else
        echo -e "${GREEN}Verified: account '$PRESERVE_USER' (UUID: $RESTORED_USER) is present.${NC}"
    fi
    echo -e "${CYAN}Preserved settings rows: user_settings=$(printf '%s\n' "$VERIFY_ROWS" | awk -F'\t' '$1 == "user_settings" { print $2 }'), settings=$(printf '%s\n' "$VERIFY_ROWS" | awk -F'\t' '$1 == "settings" { print $2 }')${NC}"
else
    if [ "$USER_COUNT" != "0" ]; then
        echo -e "${RED}Error: Expected no user rows, found $USER_COUNT.${NC}"
        FAILED=1
    fi
fi

echo ""
if [ -n "$CHAR_TOTAL" ] && [ "${CHAR_TOTAL:-0}" -gt 0 ] 2>/dev/null; then
    echo -e "${CYAN}Characters remaining:${NC}"
    db_exec "$DB_NAME" -e "SELECT name, isDefault FROM \`$DB_NAME\`.\`character\` ORDER BY isDefault DESC, name;"
    echo ""
fi

if [ "$FAILED" -ne 0 ]; then
    echo -e "${RED}Reset finished but verification failed. Review the errors above.${NC}"
    exit 1
fi

if [ "$KEEP_SEEDS" = "false" ]; then
    echo -e "${GREEN}Data wipe verified: only the preserved account remains.${NC}"
else
    echo -e "${GREEN}Data wipe verified: only the preserved account and schema built-ins remain.${NC}"
fi

echo ""
echo -e "${GREEN}============================================================${NC}"
echo -e "${GREEN}Database reset complete!${NC}"
if [ -n "$PRESERVE_USER_UUID" ]; then
    echo -e "${GREEN}Account '$PRESERVE_USER' preserved.${NC}"
    echo -e "${CYAN}Account dump kept at: $PRESERVE_DUMP_FILE${NC}"
fi
echo -e "${GREEN}Target: $TARGET_DESC${NC}"
echo -e "${GREEN}============================================================${NC}"
echo ""
echo "Next steps:"
echo "  1. Restart the backend so its connection pool and startup migrations"
echo "     are rebuilt against the new schema:"
echo "       Ctrl-C on ./run-dev.sh and start it again, or"
echo "       docker compose restart backend"
echo "  2. Reload the app in the browser to discard the"
echo "     in-memory Apollo cache."
echo ""