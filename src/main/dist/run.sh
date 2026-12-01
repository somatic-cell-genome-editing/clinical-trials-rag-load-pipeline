#!/usr/bin/env bash
#
# Clinical Trials RAG Load Pipeline
# Updates clinical trial embeddings in vector database
#
. /etc/profile

APPNAME="clinical-trials-rag-load-pipeline"
APPDIR="/data/pipelines/$APPNAME"
SERVER=`hostname -s | tr '[a-z]' '[A-Z]'`
EMAIL_LIST="jdepons@mcw.edu"

cd $APPDIR
pwd

# Database configuration from default_db.xml
DB_OPTS="-Dspring.config=/data/pipelines/properties/default_db.xml"
LOG4J_OPTS="-Dlogging.config=file://$APPDIR/properties/log4j2.xml -Dlog.dir=$APPDIR/logs"
export CLINICAL_TRIALS_RAG_LOAD_PIPELINE_OPTS="$DB_OPTS $LOG4J_OPTS"

# Run the pipeline using bin script (created by Gradle application plugin).
# Arguments are passed on: run.sh --dry-run reports what would change without calling OpenAI
# or changing the database.
bin/$APPNAME "$@" | tee run.log
mailx -s "[$SERVER] Clinical Trials RAG Load Pipeline Run" $EMAIL_LIST < run.log

