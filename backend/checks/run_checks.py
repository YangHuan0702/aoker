#!/usr/bin/env python3
"""Run JDK 21 lifecycle checks after Maven compile, using the local Maven cache."""
import argparse
import os
from pathlib import Path
import subprocess

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--maven-repository", type=Path, default=Path.home() / ".m2/repository")
args = parser.parse_args()
backend = Path(__file__).resolve().parents[1]
classpath = [backend / "platform-api/target/classes", backend / "executor/target/classes"]
# Include runtime libraries only; Maven plugin dependencies can shadow runtime versions.
artifacts = {"jackson-annotations", "jackson-core", "jackson-databind", "jakarta.validation-api",
             "spring-web", "spring-core", "spring-jcl", "spring-beans", "spring-context",
             "spring-aop", "spring-expression", "spring-tx", "micrometer-observation",
             "micrometer-commons", "mybatis"}
classpath.extend(p for p in sorted(args.maven_repository.rglob("*.jar")) if p.parent.parent.name in artifacts)
result = subprocess.run(["java", "--class-path", os.pathsep.join(map(str, classpath)),
                str(Path(__file__).with_name("LifecycleChecks.java"))], check=False)
raise SystemExit(result.returncode)
