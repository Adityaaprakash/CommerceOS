@org.springframework.modulith.ApplicationModule(
        id = "tenancy",
        displayName = "Tenancy",
        allowedDependencies = {"identity :: application", "shared :: *"})
package com.commerceos.tenancy;
