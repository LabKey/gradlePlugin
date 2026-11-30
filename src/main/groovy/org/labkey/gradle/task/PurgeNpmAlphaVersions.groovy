/*
 * Copyright (c) 2021-2026 LabKey Corporation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.labkey.gradle.task

import groovy.json.JsonSlurper
import org.apache.commons.lang3.StringUtils
import org.apache.hc.client5.http.classic.methods.HttpDelete
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse
import org.apache.hc.client5.http.impl.classic.HttpClients
import org.apache.hc.core5.http.HttpStatus
import org.gradle.api.GradleException
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import org.labkey.gradle.plugin.NpmRun

import java.util.stream.Collectors

@UntrackedTask(because="External side effects only")
abstract class PurgeNpmAlphaVersions extends PurgeNpmVersions
{
    private static final String REPOSITORY_NAME = 'libs-client-local'
    public static final String ALPHA_PREFIX_PROPERTY = 'alphaPrefix'
    public static final String[] PACKAGE_NAMES = [
            '@labkey/api',
            '@labkey/assayreport',
            '@labkey/build',
            '@labkey/components',
            '@labkey/ehr',
            '@labkey/eslint-config',
            '@labkey/premium',
            '@labkey/test',
            '@labkey/themes'
    ]

    @Input
    final abstract Property<String> alphaPrefixProp = project.objects.property(String).convention((project.hasProperty(ALPHA_PREFIX_PROPERTY) ? (String) project.property(ALPHA_PREFIX_PROPERTY) : null))

    @TaskAction
    void purgeVersions()
    {
        if (!alphaPrefixProp.isPresent() || StringUtils.isEmpty(alphaPrefixProp.get().trim()))
            throw new GradleException("No value provided for alphaPrefix.")
        String alphaPrefix = alphaPrefixProp.get()
        String[] undeletedVersions = []
        for (String packageName : PACKAGE_NAMES)
        {
            logger.quiet("Considering ${packageName}...")
            List<String> alphaVersions = getNpmAlphaVersions(packageName, alphaPrefix)
            if (alphaVersions == null)
                logger.quiet("Package ${packageName} not found.")
            else {
                logger.quiet("Found ${alphaVersions.size()} versions with alpha prefix ${alphaPrefix} in package ${packageName}")
                if (!alphaVersions.isEmpty()) {
                    alphaVersions.forEach(version -> {
                        if (isDryRun.get())
                            logger.quiet("Removing version ${version} of package ${packageName} -- Skipped for dry run")
                        else {
                            logger.quiet("Removing version ${version} of package ${packageName}")
                            if (!makeDeleteRequest(packageName, version)) {
                                undeletedVersions += "${packageName}: ${version}"
                            }
                        }
                    })
                }
            }
        }
        if (undeletedVersions.size() > 0)
            throw new GradleException("The following versions were not deleted.\n${undeletedVersions}\nCheck the log for more information.")
    }


    private static List<String> getNpmAlphaVersions(String packageName, String alphaPrefix)
    {
        String alphaPrefixPattern = ".+-" + alphaPrefix + "\\.\\d+"
        String output = (NpmRun.getNpmCommand() + " view ${packageName} versions --json").execute().text
        if (!StringUtils.isEmpty(output)) {
            def parsedJson = new JsonSlurper().parseText(output)
            if (parsedJson instanceof String) {
                if (parsedJson.matches(alphaPrefixPattern))
                    return List.of(parsedJson)
                else
                    return Collections.emptyList()
            }
            else if (parsedJson instanceof ArrayList) {
                return parsedJson.stream().filter(version -> {
                    version.matches(alphaPrefixPattern)
                }).collect(Collectors.toList()) as List<String>
            } else
                throw new GradleException("Error retrieving versions for package ${packageName}: ${parsedJson.error}")
        }
        return null
    }

    /**
     * This uses the Artifactory REST Api to request a deletion of a particular package and version.  There does
     * not appear to be a way to request deletion of multiple versions at once.  Also, though it might seem natural
     * to use "npm unpublish" for this deletion, this does not work with artifactory, possibly due to this long-standing
     * issue: https://github.com/npm/npm-registry-client/issues/41
     * The command appears to work, returning a 200 status code when you use --verbose logging, but the artifact doesn't
     * go anywhere.
     *
     * Another possibility here would be to use the same action as is used in the Web UI.  There, Artifactory sends
     * a POST request to:
     *     Request URL: https://artifactory.labkey.com/artifactory/ui/artifactactions/delete
     * with parameters
     *     repoKey: libs-client-local
     *     path: "@labkey/components/-/@labkey/components-2.14.2-fb-update-react-select.1.tgz"
     * The REST API seems a better approach, though.
     * @param packageName the package whose version is to be deleted, including the scope (e.g., @labkey/components)
     * @param version the version of the pacakge to delete (e.g., 2.14.2-fb-update-react-select.1)
     * @return true if deletion was successful, false otherwise
     * @throws GradleException if the delete request throws an exception
     */
    boolean makeDeleteRequest(String packageName, String version)
    {
        CloseableHttpClient httpClient = HttpClients.createDefault()
        String endpoint = artifactoryUrl.get()
        boolean success = true
        if (!endpoint.endsWith("/"))
            endpoint += "/"

        // The coordinates of the packages look like this: "@labkey/components/-/@labkey/components-2.14.2-fb-update-react-select.1.tgz"
        endpoint += REPOSITORY_NAME + "/" + packageName + "/-/" + packageName + "-" + version + ".tgz"
        logger.debug("Making delete request for package ${packageName} and version ${version} via endpoint ${endpoint}")
        try
        {
            HttpDelete httpDelete = new HttpDelete(endpoint)
            // N.B. Using Authorization Bearer with an API token does not currently work
            httpDelete.setHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString("${artifactoryUser.get()}:${artifactoryPassword.get()}".getBytes()))
            CloseableHttpResponse response = httpClient.execute(httpDelete)
            int statusCode = response.getCode()
            if (statusCode != HttpStatus.SC_OK && statusCode != HttpStatus.SC_NO_CONTENT) {
                logger.error("Unable to delete using ${endpoint}: ${statusCode} ${response.getReasonPhrase()}")
                success = false
            }
            response.close()
            return success
        }
        catch (Exception e)
        {
            throw new GradleException("Problem executing delete request with url ${endpoint}", e)
        }
        finally
        {
            httpClient.close()
        }
    }
}
