# Security policy

## Reporting a vulnerability

Please don't open a public issue for a security problem. Report it privately through GitHub instead: on the repository's **Security** tab, choose **Report a vulnerability**. You'll get an answer within a week, and a fix or a plan for one as soon as the problem is confirmed.

Please include what you found, how to reproduce it, and which version you used (`GET /actuator/info` shows it).

## Supported versions

Only the latest release gets security fixes until version 1.0.

## How Kheya handles sensitive data

- Outside the `local` environment the API needs keys, and the app refuses to start without them. Keys are compared in constant time and never logged or stored.
- Connection credentials are references to secrets (`{"secret": "name"}`, resolved from the environment), never values in definition files, and are masked in API answers and logs.
- Errors and logs name the type and length of a record's value, never the value itself. Run logs keep an exception's class, not its message.
