package com.juanmaav.blueprint.api.controllers

import com.juanmaav.blueprint.api.dto.CreateUserRequest
import com.juanmaav.blueprint.api.dto.PagedUsersResponse
import com.juanmaav.blueprint.api.dto.ProfileAccountResponse
import com.juanmaav.blueprint.api.dto.ProfilePreferencesResponse
import com.juanmaav.blueprint.api.dto.UpdateUserRequest
import com.juanmaav.blueprint.api.dto.UserProfileResponse
import com.juanmaav.blueprint.api.dto.UserResponse
import com.juanmaav.blueprint.core.domain.User
import com.juanmaav.blueprint.core.domain.UserProfile
import com.juanmaav.blueprint.core.port.input.CreateUserPort
import com.juanmaav.blueprint.core.port.input.GetUserPort
import com.juanmaav.blueprint.core.port.input.GetUserProfilePort
import com.juanmaav.blueprint.core.port.input.LinkAccountPort
import com.juanmaav.blueprint.core.port.input.ListUsersPort
import com.juanmaav.blueprint.core.port.input.UpdateUserPort
import com.juanmaav.blueprint.core.port.input.UserChanges
import io.smallrye.common.annotation.RunOnVirtualThread
import jakarta.enterprise.context.RequestScoped
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import org.jboss.resteasy.reactive.ResponseStatus

@Path("/users")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RequestScoped
@RunOnVirtualThread
class UserController
    @Inject
    constructor(
        private val createUserPort: CreateUserPort,
        private val getUserPort: GetUserPort,
        private val listUsersPort: ListUsersPort,
        private val updateUserPort: UpdateUserPort,
        private val linkAccountPort: LinkAccountPort,
        private val getUserProfilePort: GetUserProfilePort,
    ) {
        @POST
        @ResponseStatus(201)
        fun create(request: CreateUserRequest): UserResponse {
            val user =
                User.create(
                    name = request.name,
                    email = request.email,
                    age = request.age,
                )

            return createUserPort.execute(user).toResponse()
        }

        @GET
        @Path("/{id}")
        fun getById(
            @PathParam("id") id: String,
        ): UserResponse = getUserPort.execute(id).toResponse()

        @GET
        @Path("/{id}/profile")
        fun profile(
            @PathParam("id") id: String,
        ): UserProfileResponse = getUserProfilePort.execute(id).toResponse()

        @PUT
        @Path("/{id}")
        fun update(
            @PathParam("id") id: String,
            request: UpdateUserRequest,
        ): UserResponse =
            updateUserPort
                .execute(
                    id = id,
                    changes = UserChanges(name = request.name, email = request.email, age = request.age),
                    expectedVersion = request.version,
                ).toResponse()

        @POST
        @Path("/{id}/account")
        // Takes no body, so whatever Content-Type the client sends with it is fine.
        @Consumes(MediaType.WILDCARD)
        fun linkAccount(
            @PathParam("id") id: String,
        ): UserResponse = linkAccountPort.execute(id).toResponse()

        @GET
        fun list(
            @QueryParam("page") @DefaultValue("1") page: Int,
            @QueryParam("limit") @DefaultValue("10") limit: Int,
        ): PagedUsersResponse {
            val result = listUsersPort.execute(page, limit)
            return PagedUsersResponse(
                users = result.items.map { it.toResponse() },
                page = result.page,
                limit = result.limit,
                total = result.total,
            )
        }
    }

private fun User.toResponse(): UserResponse =
    UserResponse(
        id = id,
        name = name,
        email = email,
        version = checkNotNull(version) { "persisted user must have a version" },
        accountId = accountId,
    )

private fun UserProfile.toResponse(): UserProfileResponse =
    UserProfileResponse(
        user = user.toResponse(),
        account = account?.let { ProfileAccountResponse(it.id, it.status) },
        preferences = ProfilePreferencesResponse(preferences.email, preferences.push),
    )
