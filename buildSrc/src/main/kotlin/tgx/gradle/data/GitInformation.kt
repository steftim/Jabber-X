package tgx.gradle.data

import java.net.URI

data class GitInformation(
  val commitHashShort: String,
  val commitHashLong: String,
  val commitDate: Long,
  val remoteUrl: String,
  val commitAuthor: String
) {
  val commitUrl: String = when (val host = URI.create(remoteUrl).host) {
    "github.com" -> "$remoteUrl/tree/$commitHashLong"
    "codeberg.org" -> "$remoteUrl/src/commit/$commitHashLong"
    else -> error("Links to commits are not known for $host")
  }
}
