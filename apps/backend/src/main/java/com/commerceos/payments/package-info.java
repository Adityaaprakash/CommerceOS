@org.springframework.modulith.ApplicationModule(
        id = "payments",
        displayName = "Payments",
        allowedDependencies = {"tenancy", "orders", "shared :: *"})
package com.commerceos.payments;
