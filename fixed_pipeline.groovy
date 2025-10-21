pipeline {
    agent {
        label 'ESA_QA_10.0'
    }
    environment {
        VENV_DIR = "${env.WORKSPACE}/venv"
        SAMPLE_APP_REPO_URL = "https://source.protegrity.com/developer-edition/protegrity-developer-python.git"
        SAMPLE_APP_CLONE_REPO_FOLDER="protegrity-developer-python"
    }

    parameters {
        string(name: 'BRANCH_TO_BUILD', defaultValue: 'main', description: 'The Branch to Build')
        booleanParam(name: 'RUN_UNIT_TESTS', defaultValue: true, description: 'Run Unit Tests')
    }

    
    stages {
        stage("Run inside docker") {
            agent {
                docker {
                    image 'artifactory.protegrity.com/docker-registry/dev-edition-build-image:1'
                    args '-u root --privileged'
                    label 'ESA_QA_10.0'
                }
            }
            stages {
                stage("Checkout") {
                    steps {
                        script {
                            println "Checkout ... ${SAMPLE_APP_REPO_URL}, branch: ${params.BRANCH_TO_BUILD}"
                            checkout([$class: 'GitSCM',
                            branches: [[name: "${params.BRANCH_TO_BUILD}"]],
                            doGenerateSubmoduleConfigurations: false,
                            extensions: [[$class: 'RelativeTargetDirectory', relativeTargetDir: "${env.SAMPLE_APP_CLONE_REPO_FOLDER}"],
                                        [$class: 'CheckoutOption', timeout: 30]],
                            submoduleCfg: [],
                            userRemoteConfigs: [[credentialsId: 'Gitlab-Jenkins-Cred', url: "${env.SAMPLE_APP_REPO_URL}"]])
                            println "Checkout ... ${SAMPLE_APP_REPO_URL}, branch: ${params.BRANCH_TO_BUILD} completed"
                        }
                    }
                }


                stage('Setup Environment') {
                    steps {
                        script {
                            sh '''
                                # Create virtual environment
                                python3 -m venv ${VENV_DIR}
                                . ${VENV_DIR}/bin/activate

                                # Upgrade pip and install build tool inside venv
                                ${VENV_DIR}/bin/pip install build
                            '''
                            def version = sh(
                                script: '''
                                    ${VENV_DIR}/bin/python -c "import tomllib; print(tomllib.load(open('protegrity-developer-python/pyproject.toml', 'rb'))['project']['version'])"
                                ''',
                                returnStdout: true
                            ).trim()
                            echo "Project Version: ${version}"
                            env.PROJECT_VERSION = version

                            echo "Project version from env :: ${PROJECT_VERSION}"
                        }
                    }
                }

                 stage('Snyk Analysis on wrappers'){
                    steps {
                        withPAM360Credentials([['resourceName': 'SNYK_SERVICE_ACCOUNT','accountName': 'devops-ap','secretMapping' : [['pmpKey': 'TOKEN','envVar':'SNYK_TOKEN']]]]) {
                            script {
                            
                                sh '''
                                cd ${WORKSPACE}
                                curl https://artifactory.protegrity.com:443/artifactory/third-party-software/snyk/snyk-linux -o snyk
                                chmod +x ./snyk
                                ./snyk auth $SNYK_TOKEN
                                . ${VENV_DIR}/bin/activate
                                ${VENV_DIR}/bin/pip install -r ${SAMPLE_APP_CLONE_REPO_FOLDER}/requirements.txt
                                ./snyk monitor --all-projects --remote-repo-url=ap/protegrity-developer-python --target-reference=${BRANCH_TO_BUILD}
                                '''
                            }
                        }
                    }
                }

                stage('Run unit tests') {
                    when {
                        expression { return params.RUN_UNIT_TESTS == true }
                    }
                    steps {
                        dir("${WORKSPACE}/${SAMPLE_APP_CLONE_REPO_FOLDER}") {
                            sh '''
                                sed -i -e '/^bdd_features_base_dir[[:space:]]*=/ s/^/; /' -e '/^[[:space:]]*tests\\/e2e[[:space:]]*$/ s/^/; /' pytest.ini
                                . ${VENV_DIR}/bin/activate
                                ${VENV_DIR}/bin/pip install -r requirements.txt
                                # Run tests with coverage and generate XML report
                                pip install coverage
                                export DEV_EDITION_EMAIL=doe@protegrity
                                export DEV_EDITION_API_KEY=my-dummy-key
                                export DEV_EDITION_PASSWORD=my-dummy-pass
                                ${VENV_DIR}/bin/pip install coverage allure-pytest
                                ${VENV_DIR}/bin/pip uninstall -y allure-pytest-bdd
                                pip freeze
                                coverage run -m pytest --alluredir=allure-results
                                ${VENV_DIR}/bin/coverage xml
                            
                                #chmod 777 -R ${WORKSPACE}/${SAMPLE_APP_CLONE_REPO_FOLDER}/allure-results
                                #chown -R ${USER}:${GROUP} ${WORKSPACE}/${SAMPLE_APP_CLONE_REPO_FOLDER}/allure-results
                                #apt-get update && apt-get install -y unzip wget
                                #mkdir -p /jenkins/tools/ru.yandex.qatools.allure.jenkins.tools.AllureCommandlineInstallation/Allure_2.13.0
                                #wget https://repo.maven.apache.org/maven2/io/qameta/allure/allure-commandline/2.13.0/allure-commandline-… -O /tmp/allure.zip
                               # unzip /tmp/allure.zip -d /jenkins/tools/ru.yandex.qatools.allure.jenkins.tools.AllureCommandlineInstallation/Allure_2.13.0
                               # chmod +x /jenkins/tools/ru.yandex.qatools.allure.jenkins.tools.AllureCommandlineInstallation/Allure_2.13.0/allure-2.13.0/bin/allure
                               # /jenkins/tools/ru.yandex.qatools.allure.jenkins.tools.AllureCommandlineInstallation/Allure_2.13.0/allure-2.13.0/bin/allure generate allure-results --clean -o allure-report
                            '''
                            // allure([
                            //     jdk: '',
                            //     reportBuildPolicy: 'ALWAYS',
                            //     includeProperties: false,
                            //     properties: [],
                            //     results: [
                            //         [path:"allure-results"]
                            //         ]
                            // ])


                            stash includes: 'coverage.xml', name: 'coverage-report'
                        }
                    }
                }

                stage('Build Python wrapper') {
                    steps {
                        dir("${WORKSPACE}/${SAMPLE_APP_CLONE_REPO_FOLDER}") {
                            sh '''
                                . ${VENV_DIR}/bin/activate
                                ${VENV_DIR}/bin/python -m build
                                chown -R ubuntu:ubuntu ${WORKSPACE}/
                            '''
                        }
                    }
                }

                stage('Publish artifacts to artifactory') {
                    environment{
                        PUBLISH_PATH="protegrity-editions/developer/dev-edition/${PROJECT_VERSION}/${BRANCH_NAME}/${BUILD_NUMBER}/"
                    }
                    steps{
                        echo 'Publishing Dev Edition Builds to Artifactory'
                        rtUpload (
                            serverId: "Artifactory-PRO-X",
                            spec: """{
                                "files": [
                                    {
                                        "pattern": "${WORKSPACE}/${SAMPLE_APP_CLONE_REPO_FOLDER}/dist/*.whl",
                                        "target": "${PUBLISH_PATH}",
                                        "flat": true
                                    }
                                ]
                            }"""
                        )

                    }
                }

                stage('Archive Artifacts') {
                    steps {
                        archiveArtifacts artifacts: "${SAMPLE_APP_CLONE_REPO_FOLDER}/dist/*.whl", fingerprint: true
                    }
                }

            }
        }
        stage("sonarqube analysis") {
            agent {
            label 'BA_SONAR'
        }
        steps {
            script {
            
            // SonarQube analysis
            // Clone is required as this is external clone
            println "Checkout ... ${SAMPLE_APP_REPO_URL}, branch: ${params.BRANCH_TO_BUILD}"
            checkout([$class: 'GitSCM',
            branches: [[name: "${params.BRANCH_TO_BUILD}"]],
            doGenerateSubmoduleConfigurations: false,
            extensions: [[$class: 'RelativeTargetDirectory', relativeTargetDir: "${env.SAMPLE_APP_CLONE_REPO_FOLDER}"],
                [$class: 'CheckoutOption', timeout: 30]],
            submoduleCfg: [],
            userRemoteConfigs: [[credentialsId: 'Gitlab-Jenkins-Cred', url: "${env.SAMPLE_APP_REPO_URL}"]])
            println "Checkout ... ${SAMPLE_APP_REPO_URL}, branch: ${params.BRANCH_TO_BUILD} completed"
            
            // Initialize coverageArg variable with empty string
            def coverageArg = ""
            if (params.RUN_UNIT_TESTS == true) {
                unstash 'coverage-report'
                sh "cp coverage.xml ${env.SAMPLE_APP_CLONE_REPO_FOLDER}/coverage.xml"
                coverageArg = "-Dsonar.python.coverage.reportPaths=${env.SAMPLE_APP_CLONE_REPO_FOLDER}/coverage.xml"
            }
            // Clone done
            catchError(buildResult: 'UNSTABLE', stageResult: 'UNSTABLE') {
                def scannerHome = tool 'SonarQube Scanner';
                withSonarQubeEnv('SonarQube-DevTest') {
                print(scannerHome)
                sh """#!/bin/bash
                ${scannerHome}/bin/sonar-scanner \
                -Dsonar.host.url=https://sonarqubetest.protegrity.com/ \
                -Dsonar.branch.name=${params.BRANCH_TO_BUILD} \
                -Dsonar.projectName=${SAMPLE_APP_CLONE_REPO_FOLDER} \
                -Dsonar.projectVersion=1.0.0 \
                -Dsonar.projectKey=${SAMPLE_APP_CLONE_REPO_FOLDER} \
                -Dsonar.sources=${WORKSPACE} \
                -Dsonar.projectBaseDir=${SAMPLE_APP_CLONE_REPO_FOLDER} \
                -Dsonar.c.file.suffixes=- \
                -Dsonar.cpp.file.suffixes=- \
                -Dsonar.objc.file.suffixes=- \
                -Dsonar.exclusions=**/tests/**,**/testsdir/** \
                ${coverageArg}
                """
                }
                echo 'Check Qualitygate status'
                def qualitygate = waitForQualityGate()
                if (qualitygate.status != "OK") {
                error "Pipeline aborted due to quality gate coverage failure: ${qualitygate.status}"
                }
            }
            }
        }
        }
    }
}