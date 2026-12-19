#!/usr/bin/env bash

# The JVM may print options (including credentials) before the version line.
# Extract only the version number and never echo the rest of the diagnostic.
user_service_java_version() {
  local output line
  local pattern='^(openjdk|java) version "([0-9][0-9a-zA-Z.+_-]*)"'
  output="$("$1" -version 2>&1)" || return 1
  while IFS= read -r line; do
    if [[ "${line}" =~ ${pattern} ]]; then
      printf '%s\n' "${BASH_REMATCH[2]}"
      return 0
    fi
  done <<< "${output}"
  return 1
}

ensure_java_21() {
  local current_version java_21_home version
  local supported='^21([.+_-]|$)'
  current_version="$(user_service_java_version java || printf unavailable)"
  if [[ "${current_version}" =~ ${supported} ]]; then
    return 0
  fi

  local resolver="${JAVA_21_HOME_RESOLVER:-}"
  if [[ -z "${resolver}" && -x /usr/libexec/java_home ]]; then
    resolver="/usr/libexec/java_home"
  fi
  if [[ -x "${resolver}" ]] &&
    java_21_home="$("${resolver}" -v 21 2>/dev/null)" &&
    [[ -n "${java_21_home}" && -x "${java_21_home}/bin/java" ]] &&
    version="$(user_service_java_version "${java_21_home}/bin/java")" &&
    [[ "${version}" =~ ${supported} ]]; then
    export JAVA_HOME="${java_21_home}"
    export PATH="${JAVA_HOME}/bin:${PATH}"
    return 0
  fi

  echo "UserService requires Java 21, current runtime: ${current_version}" >&2
  return 1
}
