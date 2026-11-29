@org.springframework.modulith.ApplicationModule(
        id = "tenancy",
        displayName = "Tenancy",
        allowedDependencies = {"identity", "shared :: *"})
package com.commerceos.tenancy;
