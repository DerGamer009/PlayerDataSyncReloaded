// Build for ci.craftingstudiopro.dev (agent apps-builder: JDK 25/21/17, Python 3).
// Same checks as .github/workflows/ci.yml, so a green Jenkins build and a green
// GitHub run mean the same thing. Jars are archived on every branch.
pipeline {
    agent { label 'linux && gradle' }

    options {
        timestamps()
        ansiColor('xterm')
        timeout(time: 45, unit: 'MINUTES')
        buildDiscarder(logRotator(numToKeepStr: '30', artifactNumToKeepStr: '10'))
        disableConcurrentBuilds(abortPrevious: true)
    }

    // jdk25 is a tool on the controller (CasC) pointing at /opt/java/jdk25;
    // it sets JAVA_HOME and puts its bin first on PATH.
    tools {
        jdk 'jdk25'
    }

    environment {
        // Gradle uses the agent's JDKs as toolchains instead of downloading them.
        JDK_PATHS = '/opt/java/jdk17,/opt/java/openjdk,/opt/java/jdk25'
        GRADLE_OPTS = '-Dorg.gradle.daemon=false'
    }

    stages {
        stage('Repository checks') {
            steps {
                sh 'python3 scripts/ci/repo_hygiene.py'
            }
        }

        stage('Build and test') {
            steps {
                sh 'chmod +x gradlew'
                sh './gradlew build --stacktrace --console=plain -Porg.gradle.java.installations.paths=$JDK_PATHS'
            }
            post {
                always {
                    junit allowEmptyResults: true, testResults: '**/build/test-results/test/*.xml'
                    recordIssues enabledForFailure: true, tools: [java()]
                }
            }
        }

        stage('Verify jars') {
            steps {
                sh 'python3 scripts/ci/verify_release.py build/libs'
            }
        }
    }

    post {
        success {
            script {
                def version = readProperties(file: 'gradle.properties').version
                currentBuild.description = version
            }
            archiveArtifacts artifacts: 'build/libs/PlayerDataSyncReloaded-*.jar', fingerprint: true
        }
        cleanup {
            cleanWs(deleteDirs: true, notFailBuild: true)
        }
    }
}
