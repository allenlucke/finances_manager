#!/bin/sh
# Set a new sign-in passphrase when the old one is lost. Run through `make reset-passphrase`.
#
# Nothing can email a link, so recovery is from the machine: whoever can reach the database owns
# the account (docs/RUNBOOK.md, section 4). The passphrase is typed here, twice, never echoed and
# never passed as an argument. It is hashed inside the api container by the encoder sign-in uses,
# and written through a psql variable so that no character of the hash is read by a shell. Open
# sessions are ended, because a reset that leaves an old session signed in has not reset much.
# Passkeys are left alone.
set -eu

# RESET_COMPOSE and RESET_URL point this at another stack; the test of this script uses them to run
# against the throwaway one, never the dev one.
COMPOSE="${RESET_COMPOSE:-docker compose -f infra/docker-compose.yml --env-file .env}"
URL="${RESET_URL:-http://localhost:4200}"

# </dev/null on every exec that is not being fed: exec attaches standard input and would swallow
# what is typed next.
if ! $COMPOSE exec -T api true </dev/null 2>/dev/null; then
  echo "The dev stack is not running. Run 'make up' first."
  exit 1
fi

who=$($COMPOSE exec -T db sh -c \
  'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Atc "SELECT count(*) || chr(124) || coalesce(min(lower(email)), chr(45)) FROM app_user"' </dev/null)
count=${who%%|*}
email=${who#*|}
if [ "$count" != "1" ]; then
  echo "Expected exactly one account and found $count. Nothing was changed."
  exit 1
fi

echo "Setting a new passphrase for $email."
trap 'stty echo 2>/dev/null || true' EXIT INT TERM
printf "New passphrase (at least 12 characters; nothing shows as you type): "
stty -echo 2>/dev/null || true
IFS= read -r one
stty echo 2>/dev/null || true
echo
printf "Again: "
stty -echo 2>/dev/null || true
IFS= read -r two
stty echo 2>/dev/null || true
echo

if [ "$one" != "$two" ]; then
  echo "Those two did not match. Nothing was changed."
  exit 1
fi

if ! hash=$(printf '%s\n' "$one" | $COMPOSE exec -T api java -cp /app/app.jar \
    -Dloader.main=llc.feelingfroggy.finances.tools.PassphraseHash \
    org.springframework.boot.loader.launch.PropertiesLauncher); then
  echo "Nothing was changed."
  exit 1
fi
one=
two=

case "$hash" in
  "{bcrypt}"*) ;;
  *)
    echo "The hash did not come back as expected. Nothing was changed."
    exit 1
    ;;
esac

# The first line on standard input is the hash; the rest is the SQL, read by psql itself, which is
# the only place a psql variable is filled in (a -c command is sent to the server as written).
SQL_SET="UPDATE app_user SET password_hash = :'h', version = version + 1;"
SQL_END="DELETE FROM spring_session;"
if ! printf '%s\n%s\n%s\n' "$hash" "$SQL_SET" "$SQL_END" | $COMPOSE exec -T db sh -c \
    'read -r h; psql -q -1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -v ON_ERROR_STOP=1 -v h="$h" -f -'; then
  echo "The database refused the change."
  exit 1
fi

echo "Done. Sign in at $URL as $email with the new passphrase."
echo "Let the browser save it this time."
