# User Service (egov-user)

<p>User Service (egov-user) is used for user data management and providing functionality to login and logout into UPYOG system </p>

### DB UML Diagram

- NA

### Service Dependencies

- MDMS Service (egov-mdms-service)
- Encryption Service (egov-enc-service)
- OTP Service (egov-otp)
- Filestore Service (egov-filestore)


### Swagger API Contract

- https://editor.swagger.io/?url=https://raw.githubusercontent.com/upyog/UPYOG/master/core-services/docs/egov-user-contract.yml#!/

## Service Details

Feature List:
- Employee:
  - User registration
  - Search user
  - Update user details
  - Forgot password
  - Change password
  - User role mapping(Single ulb to  multiple role)
  - Enable employee to login into UPYOG system based on password.

- Citizen:
  - Create user
  - Update user
  - Search user
  - User registration using OTP
  - OTP based login

Only the latest OTP sent to a mobile number is accepted, for password reset, OTP login and registration alike. egov-otp
accepts every unexpired, unused OTP of the number, so after "Resend OTP" egov-user rejects the earlier one like a wrong
OTP, with a second error field `OTP.SUPERSEDED`. The check reads egov-otp's `eg_token` table, so egov-user and egov-otp
must share the database; if it cannot be read, the OTP is accepted as before and an error is logged.


#### Configurations

NA

### API Details


a) `POST /citizen/_create`

Create citizen with OTP validation. If `citizen.registration.withlogin.enabled` property in applications.properties is `true` then created citizen would be logged in automatically and he would get information to access platform services, ex:- auth token, refresh token etc.
The user name and OTP may be sent RSA-encrypted with the key from `GET /auth/publickey`; plaintext is accepted as before.

b) `POST /users/_createnovalidate`

Create user without any otp validation.

c) `POST /_search`

End-point to search the users by providing userSearchRequest. In Request if there is no active filed value, it will fetch only active users.
The available search parameters are more in interservice call as compared to call coming externally.

d) `POST /v1/_search`

Similar to `/_search` endpoint except there is no default value provided for search active/inactive users.

e) `POST /_details`

End-point to fetch the user details by access-token

f) `POST /users/_updatenovalidate`

End-point to update the user details without OTP validations. User's username, type and tenantId are not updated and ignored in update.

g) `POST /profile/_update`

End-point to update user profile. This allows partial update on user's account.

h) `POST /password/_update`

End-point to update the password for loggedInUser. The existing password is validated before updating new password.

i) `POST /password/nologin/_update`

End-point to update the password for non logged in user. The OTP is validated before updating new password.

j) `POST /_logout`

Endpoint to logout session

k) `POST /user/oauth/token`

Endpoint for login. If the user is citizen the login is otp based else it is password based.

The following endpoints harden login and password changes from the browser (`OAuthController`). Credential fields
may be RSA-encrypted (RSA-OAEP, SHA-256) with the public key; plaintext over TLS is also accepted.

l) `GET /auth/publickey`

Returns `{publicKey}`: the base64 (X.509/SPKI) RSA public key the browser encrypts credentials with.

m) `GET /auth/captcha`

Returns `{captchaId, image}`: a server-generated CAPTCHA as a PNG data URI and an opaque, signed, single-use id
(valid for `auth.captcha.ttl-seconds`).

n) `POST /authenticate`

Form-encoded login (`username`, `password`, `userType`, `tenantId`, `scope`, `grant_type`, `captchaId`,
`captchaAnswer`). Employee logins must carry a valid CAPTCHA (`auth.captcha.required`); citizen OTP logins need
none and are always made as `CITIZEN`. Returns the `/user/oauth/token` response. A new login ends the user's previous
session (one active session per user).

o) `POST /forget/_password`

Forgot password for a user who is not logged in, authorised by OTP. Checks the password policy before the OTP is
used, then calls `/password/nologin/_update`. Errors carry user-facing codes such as `INVALID_OTP` (wrong OTP),
`OTP_EXPIRED` (the OTP was right but has expired), `INVALID_PASSWORD`, `INVALID_USERNAME`. egov-otp rejects an expired
OTP exactly like a wrong one, so a rejected OTP is compared with the user's 3 latest expired, unused OTPs, read from
egov-otp's `eg_token` table. This read-only check needs egov-user and egov-otp on the same database; if it fails, the
answer stays `INVALID_OTP`.
An OTP that "Resend OTP" has replaced is answered `OTP_SUPERSEDED` (see the OTP note under Features).

p) `POST /update/_password`

Password change for the logged-in user. Checks the password policy, then calls `/password/_update`. Errors carry
user-facing codes such as `INCORRECT_CURRENT_PASSWORD`, `INVALID_PASSWORD`.

Both password endpoints answer `ENCRYPTION_KEY_MISMATCH` (before anything is validated, so the OTP stays usable) when
a field is encrypted with a public key this instance does not hold: the page fetched it before a restart with a new
ephemeral key, or from another replica. Setting `AUTH_RSA_PRIVATE_KEY` avoids this.

All of these except `/update/_password` are called before login, so the gateway must have them in its open-endpoints
whitelist. With more than one replica, set `AUTH_RSA_PRIVATE_KEY` and `AUTH_CAPTCHA_HMAC_SECRET` from a secret
shared by all replicas.


### Kafka Consumers

NA

### Kafka Producers

- ```audit_data``` : used in ```kafka.topic.audit``` application property, user service uses this topic for logging user data decryption calls.
- 
