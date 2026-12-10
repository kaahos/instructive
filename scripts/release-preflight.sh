#!/usr/bin/env bash
# Checks everything a release to Maven Central needs before anything is built, tagged
# or uploaded, so a missing secret fails in seconds rather than after the test matrix:
#
#   - VERSION is a release version (no -SNAPSHOT) and tag v$VERSION is free, or already
#     at $GITHUB_SHA (a re-run of the same release);
#   - SIGNING_KEY is an ASCII-armoured secret key that SIGNING_PASSWORD unlocks, that
#     can sign (the primary key, or SIGNING_KEY_ID's subkey: what Gradle's in-memory
#     signing uses), isn't expired or revoked, and whose public key is on a keyserver
#     Maven Central checks signatures against;
#   - MAVEN_CENTRAL_USERNAME/PASSWORD are a Portal user token the publisher API accepts,
#     and none of the modules is already published at VERSION.
#
# CI's preflight job runs it; locally, with the same variables (GITHUB_SHA defaults to
# HEAD), e.g. SIGNING_KEY="$(gpg --armor --export-secret-keys KEYID)".
# Reports every problem it finds, then exits 1 if there were any.
set -uo pipefail

# The released modules (buildSrc's Release.PROJECTS/artifactId) and their group.
GROUP=io.github.richardstartin
ARTIFACTS=(instructive-recording instructive-disassemble instructive-analyse instructive-agent)
API=https://central.sonatype.com/api/v1/publisher

problems=0
fail() { echo "::error::$*"; problems=$((problems + 1)); }
ok() { echo "ok: $*"; }

VERSION=${VERSION:-}
SIGNING_KEY=${SIGNING_KEY:-}
SIGNING_PASSWORD=${SIGNING_PASSWORD:-}
SIGNING_KEY_ID=${SIGNING_KEY_ID:-}
MAVEN_CENTRAL_USERNAME=${MAVEN_CENTRAL_USERNAME:-}
MAVEN_CENTRAL_PASSWORD=${MAVEN_CENTRAL_PASSWORD:-}
GITHUB_SHA=${GITHUB_SHA:-$(git rev-parse HEAD)}

# --- Version and tag -------------------------------------------------------------------
if [ -z "$VERSION" ]; then
    fail "a release needs a version"
elif [[ "$VERSION" == *-SNAPSHOT ]]; then
    fail "version $VERSION is a snapshot: Maven Central refuses snapshots"
elif ! [[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z.-]+)?$ ]]; then
    fail "version $VERSION isn't of the form 1.2.3 (optionally -suffix)"
else
    ok "version $VERSION"
    tag="v$VERSION"
    # An annotated tag's commit is the peeled ref (^{}); a lightweight tag's is the ref.
    if ! refs=$(git ls-remote --tags origin "refs/tags/$tag" "refs/tags/$tag^{}"); then
        fail "can't list the tags of origin"
    else
        tagged=$(echo "$refs" | awk '$2 ~ /\^\{\}$/ {print $1}')
        [ -n "$tagged" ] || tagged=$(echo "$refs" | awk 'NF {print $1}')
        if [ -z "$tagged" ]; then
            ok "tag $tag is free"
        elif [ "$tagged" = "$GITHUB_SHA" ]; then
            ok "tag $tag already at $GITHUB_SHA (a re-run)"
        else
            fail "tag $tag exists at $tagged, not at the commit being released ($GITHUB_SHA)"
        fi
    fi
fi

# --- Signing key -----------------------------------------------------------------------
if [ -z "$SIGNING_KEY" ]; then
    fail "SIGNING_KEY is empty: set it to the output of gpg --armor --export-secret-keys <KEYID>"
elif ! grep -q -- "-----BEGIN PGP PRIVATE KEY BLOCK-----" <<< "$SIGNING_KEY"; then
    fail "SIGNING_KEY isn't an ASCII-armoured secret key (no BEGIN PGP PRIVATE KEY BLOCK line; is it the public key?)"
else
    GNUPGHOME=$(mktemp -d)
    export GNUPGHOME
    trap 'gpgconf --kill all >/dev/null 2>&1; rm -rf "$GNUPGHOME"' EXIT
    if ! gpg --batch --quiet --import <<< "$SIGNING_KEY" 2> "$GNUPGHOME/import.log"; then
        fail "SIGNING_KEY doesn't import: $(tr '\n' ' ' < "$GNUPGHOME/import.log")"
    else
        listing=$(gpg --batch --with-colons --fixed-list-mode --list-secret-keys)
        primaries=$(awk -F: '$1 == "sec"' <<< "$listing" | wc -l | tr -d ' ')
        fingerprint=$(awk -F: '$1 == "fpr" {print $10; exit}' <<< "$listing")
        if [ "$primaries" != 1 ]; then
            fail "SIGNING_KEY holds $primaries secret keys; export just the one to sign with"
        else
            # The key that signs: SIGNING_KEY_ID's (primary or subkey), else the primary,
            # which Gradle's in-memory signing uses without a key id. Its line holds the
            # validity (field 2: e expired, r revoked) and capabilities (12: s signs).
            signer=$(awk -F: -v id="$(tr '[:lower:]' '[:upper:]' <<< "${SIGNING_KEY_ID#0x}")" '
                ($1 == "sec" || $1 == "ssb") { line = $0; key = $5 }
                $1 == "fpr" && line != "" {
                    if (id == "" ? line ~ /^sec/ : (key ~ id "$" || $10 ~ id "$")) { print line; exit }
                    line = ""
                }' <<< "$listing")
            if [ -z "$signer" ]; then
                fail "SIGNING_KEY_ID $SIGNING_KEY_ID isn't a key in SIGNING_KEY"
            else
                IFS=: read -r -a fields <<< "$signer"
                key_id=${fields[4]}
                case "${fields[1]}" in
                    e) fail "signing key $key_id has expired" ;;
                    r) fail "signing key $key_id is revoked" ;;
                esac
                # Sign and verify something, unlocking the key as Gradle will.
                echo "instructive release preflight" > "$GNUPGHOME/probe"
                if [[ "${fields[11]}" != *s* ]]; then
                    fail "key $key_id can't sign (capabilities '${fields[11]}'); set SIGNING_KEY_ID to its signing subkey's id"
                elif ! gpg --batch --yes --pinentry-mode loopback --passphrase-fd 3 --local-user "$key_id!" \
                        --detach-sign --armor --output "$GNUPGHOME/probe.asc" "$GNUPGHOME/probe" \
                        3<<< "$SIGNING_PASSWORD" 2> "$GNUPGHOME/sign.log"; then
                    fail "can't sign with key $key_id (is SIGNING_PASSWORD its passphrase?): $(tr '\n' ' ' < "$GNUPGHOME/sign.log")"
                elif ! gpg --batch --verify "$GNUPGHOME/probe.asc" "$GNUPGHOME/probe" 2> /dev/null; then
                    fail "a signature made with key $key_id doesn't verify"
                else
                    ok "SIGNING_KEY signs with key $key_id (primary $fingerprint)"
                fi
            fi
            # Maven Central looks the public key up on these keyservers.
            found=""
            if curl -fsS -o /dev/null "https://keyserver.ubuntu.com/pks/lookup?op=get&options=mr&search=0x$fingerprint" 2> /dev/null; then
                found=keyserver.ubuntu.com
            elif curl -fsS -o /dev/null "https://keys.openpgp.org/vks/v1/by-fingerprint/$fingerprint" 2> /dev/null; then
                found=keys.openpgp.org
            fi
            if [ -n "$found" ]; then
                ok "public key $fingerprint is on $found"
            else
                fail "public key $fingerprint isn't on keyserver.ubuntu.com or keys.openpgp.org, so Maven Central can't verify signatures: gpg --keyserver keyserver.ubuntu.com --send-keys $fingerprint"
            fi
        fi
    fi
fi

# --- Maven Central token ---------------------------------------------------------------
if [ -z "$MAVEN_CENTRAL_USERNAME" ] || [ -z "$MAVEN_CENTRAL_PASSWORD" ]; then
    fail "MAVEN_CENTRAL_USERNAME and MAVEN_CENTRAL_PASSWORD must be a Central Portal user token (Portal, View Account, Generate User Token)"
else
    before=$problems
    authorization="Authorization: Bearer $(printf '%s:%s' "$MAVEN_CENTRAL_USERNAME" "$MAVEN_CENTRAL_PASSWORD" | base64 | tr -d '\n')"
    for artifact in "${ARTIFACTS[@]}"; do
        query="namespace=$GROUP&name=$artifact&version=${VERSION:-0}"
        response=$(curl -sS -w '\n%{http_code}' -H "$authorization" "$API/published?$query" 2>&1)
        status=${response##*$'\n'}
        body=${response%$'\n'*}
        case "$status" in
            200)
                if grep -q '"published"[[:space:]]*:[[:space:]]*true' <<< "$body"; then
                    fail "$GROUP:$artifact:$VERSION is already published"
                fi ;;
            401 | 403)
                fail "Maven Central refused the user token (HTTP $status): regenerate it and update MAVEN_CENTRAL_USERNAME/PASSWORD"
                break ;;
            *)
                fail "Maven Central's publisher API answered HTTP $status for $artifact: $body"
                break ;;
        esac
    done
    [ "$problems" -gt "$before" ] || ok "Maven Central accepts the token; $GROUP:{$(IFS=,; echo "${ARTIFACTS[*]}")}:$VERSION not yet published"
fi

if [ "$problems" -gt 0 ]; then
    echo "$problems problem(s): not releasing"
    exit 1
fi
echo "ready to release $VERSION"
