package zed.rainxch.devprofile.domain.repository

import zed.rainxch.devprofile.domain.model.ContributionCalendar
import zed.rainxch.devprofile.domain.model.DeveloperProfile
import zed.rainxch.devprofile.domain.model.DeveloperRepository

interface DeveloperProfileRepository {
    suspend fun getDeveloperProfile(username: String): Result<DeveloperProfile>

    suspend fun getDeveloperRepositories(username: String): Result<List<DeveloperRepository>>

    suspend fun getContributionCalendar(username: String): Result<ContributionCalendar>

    suspend fun getFollowList(
        username: String,
        followers: Boolean,
    ): Result<List<zed.rainxch.devprofile.domain.model.FollowUser>>
}
